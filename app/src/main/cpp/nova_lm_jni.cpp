#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "mixed_tokenizer.h"
#include "nova_context_helpers.h"
#include "tree_lm.h"

#define LOG_TAG "NovaLmJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr size_t kContextChars = 30;       // Matches nova.schema.yaml context: 30
constexpr size_t kBpeV3ContextChars = 180; // Matches nova_lm.cc prepare() bpe_v3 window
constexpr float kReadingWeight = 0.5f;     // Matches nova.schema.yaml reading_weight: 0.5
constexpr float kUnseenPenalty = -20.0f;   // Matches nova_lm.cc kUnseen = -20.f

struct BeamHyp {
    int node = -1;
    float score = 0.0f;
    std::u32string text;
};

struct BeamStepCache {
    std::string code;
    char32_t locked_char = U'\0';
    int tree_size_after = 0;
    std::vector<BeamHyp> beams;
};

struct BpeTokOpt {
    int tid = -1;
    std::u32string text;
    float rd_lp = 0.0f;
};

struct BpeLexJump {
    std::u32string text;
    std::vector<int> tids;
    float lex_lp = 0.0f;
};

struct BpeHyp {
    int parent_node = -1;
    int last_tid = -1;
    int node = -1;
    std::u32string text;
    float score = 0.0f;
    bool prot = false;
};

std::u32string utf8_to_u32(const std::string &s) {
    std::u32string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        char32_t cp = 0;
        size_t len = 1;
        if (c < 0x80) {
            cp = c;
            len = 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < s.size()) {
            cp = ((c & 0x1F) << 6) | (static_cast<unsigned char>(s[i + 1]) & 0x3F);
            len = 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < s.size()) {
            cp = ((c & 0x0F) << 12) |
                 ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 2]) & 0x3F);
            len = 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) |
                 ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(s[i + 2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 3]) & 0x3F);
            len = 4;
        } else {
            i += 1;
            continue;
        }
        out.push_back(cp);
        i += len;
    }
    return out;
}

std::string u32_to_utf8(const std::u32string &s) {
    return nova_lm::context_helpers::utf8(s);
}

std::vector<std::string> split_str(const std::string &s, char sep) {
    std::vector<std::string> out;
    size_t from = 0;
    for (size_t at; (at = s.find(sep, from)) != std::string::npos; from = at + 1) {
        out.push_back(s.substr(from, at - from));
    }
    out.push_back(s.substr(from));
    return out;
}

bool is_han_cp(char32_t c) {
    return (c >= 0x3400 && c <= 0x9fff) ||
           (c >= 0xf900 && c <= 0xfaff) ||
           (c >= 0x20000 && c <= 0x3ffff);
}

bool is_bpe_han(char32_t c) {
    return (c >= 0x4E00 && c <= 0x9FFF) ||
           (c >= 0x3400 && c <= 0x4DBF) ||
           (c >= 0xF900 && c <= 0xFAFF);
}

struct NativeLmSession {
    std::unique_ptr<nova_lm::MixedTokenizer> tokenizer;
    nova_lm::TreeLM lm;
    bool mixed_bpe = false;
    bool general = false;
    bool bpe_v3 = false;
    int root_id = -1;
    int unk_id = -1;
    int tree_cap = 2048;

    // Single-character vocab for character-level / mixed-BPE models
    std::unordered_map<char32_t, int> vocab;

    // 2-letter ZRM code -> filtered (token_id, char32_t) excluding rare readings (< rare_share)
    std::unordered_map<std::string, std::vector<std::pair<int, char32_t>>> allowed;

    // Rare readings & polyphone reading log-probabilities from nova_rare.txt
    std::unordered_map<std::string, std::u32string> rare;
    std::unordered_map<std::string, float> reading;
    std::unordered_set<char32_t> polyphone_chars;

    // Word counts from nova_lexicon.txt (`#total\tN`, `word\tcount`)
    std::unordered_map<std::u32string, uint32_t> lexicon;
    double lexicon_log_total = 0.0;

    // Polyphone word valid ZRM readings from nova_word_readings.txt
    std::unordered_map<std::u32string, std::vector<std::string>> word_readings;
    std::unordered_set<std::string> wr_pairs;

    // General BPE (`bpe_v3`) precomputed tables (exact desktop nova_lm.cc layout)
    std::vector<int> nl_toks;
    std::vector<int> punct_ids;
    std::unordered_map<std::string, std::vector<BpeTokOpt>> zrm_to_toks;
    std::unordered_map<std::string, std::vector<BpeLexJump>> zrm_to_lex_jumps;
    std::unordered_map<std::string, std::vector<std::pair<float, std::u32string>>> code_lex;

    // Cached context prefix in KV tree
    std::vector<int> cached_ctx_tokens;
    int ctx_tail = -1;

    // Incremental char-level beam search state
    std::vector<BeamStepCache> beam_steps;

    // Shared prefix tree & incremental bpe_v3 DP state
    nova_lm::context_helpers::TokenPrefixes token_prefixes;
    std::unordered_map<std::u32string, std::vector<int>> general_tokens;
    std::vector<std::vector<BpeHyp>> bpe_saved_dp;
    std::vector<std::string> bpe_step_sigs;
    int bpe_last_beam = 0;

    std::mutex mu;

    bool is_rare(const std::string &key, char32_t c) const {
        if (key.size() < 2) return false;
        auto it = rare.find(key.substr(0, 2));
        return it != rare.end() && it->second.find(c) != std::u32string::npos;
    }

    float reading_lp(const std::string &key, char32_t c) const {
        if (reading.empty() || key.size() < 2) return 0.0f;
        auto it = reading.find(key.substr(0, 2) + u32_to_utf8(std::u32string(1, c)));
        return it == reading.end() ? 0.0f : it->second;
    }

    bool is_wr_attested(const std::string &key, char32_t c) const {
        return key.size() >= 2 &&
               wr_pairs.count(key.substr(0, 2) + u32_to_utf8(std::u32string(1, c))) > 0;
    }

    int char_token(char32_t c) const {
        auto it = vocab.find(c);
        return it == vocab.end() ? unk_id : it->second;
    }

    const std::vector<int> &get_general_tokens(const std::u32string &s) {
        if (general_tokens.size() > 4096) {
            general_tokens.clear();
        }
        auto it = general_tokens.find(s);
        if (it != general_tokens.end()) return it->second;
        return general_tokens.emplace(s, tokenizer->encode(u32_to_utf8(s))).first->second;
    }

    void reset_tree() {
        beam_steps.clear();
        token_prefixes.clear();
        general_tokens.clear();
        bpe_saved_dp.clear();
        bpe_step_sigs.clear();
        bpe_last_beam = 0;
    }
};

std::string jstring_to_utf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return {};
    const char *chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

// Convert UTF-8 to Java String via UTF-16 so astral CJK code points never abort CheckJNI.
jstring utf8_to_jstring(JNIEnv *env, const std::string &s) {
    std::u32string u32 = utf8_to_u32(s);
    std::vector<jchar> u16;
    u16.reserve(u32.size());
    for (char32_t cp : u32) {
        if (cp <= 0xFFFF) {
            u16.push_back(static_cast<jchar>(cp));
        } else if (cp <= 0x10FFFF) {
            char32_t v = cp - 0x10000;
            u16.push_back(static_cast<jchar>(0xD800 + (v >> 10)));
            u16.push_back(static_cast<jchar>(0xDC00 + (v & 0x3FF)));
        }
    }
    return env->NewString(u16.data(), static_cast<jsize>(u16.size()));
}

void load_lexicon_file(NativeLmSession &sess, const std::string &lexicon_path) {
    sess.lexicon.clear();
    sess.lexicon_log_total = 0.0;
    if (lexicon_path.empty()) return;
    std::ifstream lex_in(lexicon_path);
    if (!lex_in.is_open()) {
        LOGE("Cannot open lexicon: %s", lexicon_path.c_str());
        return;
    }
    std::string line;
    while (std::getline(lex_in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        size_t tab = line.find('\t');
        if (tab == std::string::npos) continue;
        if (line.compare(0, tab, "#total") == 0) {
            double total = std::atof(line.c_str() + tab + 1);
            if (total > 0.0) sess.lexicon_log_total = std::log(total);
            continue;
        }
        long count = std::atol(line.c_str() + tab + 1);
        if (count > 0) {
            sess.lexicon.emplace(utf8_to_u32(line.substr(0, tab)), static_cast<uint32_t>(count));
        }
    }
    if (sess.lexicon_log_total <= 0.0) {
        sess.lexicon.clear();
    }
    LOGI("Loaded lexicon %s: entries=%zu, log_total=%.4f",
         lexicon_path.c_str(), sess.lexicon.size(), sess.lexicon_log_total);
}

void load_rare_file(NativeLmSession &sess, const std::string &rare_path) {
    sess.rare.clear();
    sess.reading.clear();
    sess.polyphone_chars.clear();
    if (rare_path.empty()) return;
    std::ifstream rare_in(rare_path);
    if (!rare_in.is_open()) {
        LOGE("Cannot open nova_rare: %s", rare_path.c_str());
        return;
    }
    double rare_share = 0.0;
    std::string line;
    while (std::getline(rare_in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        auto f = split_str(line, '\t');
        if (f.size() == 2 && f[0] == "rare_share") {
            rare_share = std::atof(f[1].c_str());
            continue;
        }
        if (f.size() < 3 || f[0].size() != 2) continue;
        double share = std::atof(f[2].c_str());
        if (share <= 0.0) continue;
        sess.reading[f[0] + f[1]] = static_cast<float>(std::log(share));
        std::u32string ch = utf8_to_u32(f[1]);
        if (ch.size() == 1) sess.polyphone_chars.insert(ch[0]);
        if (share < rare_share) sess.rare[f[0]] += ch;
    }
    LOGI("Loaded nova_rare %s: rare_share=%.4f, readings=%zu, rare_codes=%zu, poly_chars=%zu",
         rare_path.c_str(), rare_share, sess.reading.size(), sess.rare.size(), sess.polyphone_chars.size());
}

void load_word_readings_file(NativeLmSession &sess, const std::string &word_readings_path) {
    sess.word_readings.clear();
    sess.wr_pairs.clear();
    if (word_readings_path.empty()) return;
    std::ifstream wr_in(word_readings_path);
    if (!wr_in.is_open()) {
        LOGE("Cannot open nova_word_readings: %s", word_readings_path.c_str());
        return;
    }
    std::string line;
    while (std::getline(wr_in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        size_t tab = line.find('\t');
        if (tab == std::string::npos) continue;
        std::u32string w = utf8_to_u32(line.substr(0, tab));
        if (w.size() < 2) continue;
        std::vector<std::string> codes;
        for (const auto &c : split_str(line.substr(tab + 1), ',')) {
            if (c.size() == w.size() * 2) {
                codes.push_back(c);
                for (size_t i = 0; i < w.size(); ++i) {
                    sess.wr_pairs.insert(c.substr(2 * i, 2) + u32_to_utf8(std::u32string(1, w[i])));
                }
            }
        }
        if (!codes.empty()) {
            sess.word_readings.emplace(std::move(w), std::move(codes));
        }
    }
    LOGI("Loaded nova_word_readings %s: words=%zu, attested_pairs=%zu",
         word_readings_path.c_str(), sess.word_readings.size(), sess.wr_pairs.size());
}

// Exact desktop nova_lm.cc:473-637 general BPE setup (`zrm_to_toks`, `code_lex`, `zrm_to_lex_jumps`).
bool init_general_bpe_tables(NativeLmSession &sess, const std::string &charmap_path) {
    sess.root_id = sess.tokenizer->root_token_id();
    sess.unk_id = sess.tokenizer->unknown_token_id();
    if (sess.root_id < 0 || sess.root_id >= static_cast<int>(sess.lm.tokens().size())) {
        LOGE("Invalid root_token_id=%d for general model", sess.root_id);
        return false;
    }
    if (sess.lm.is_hybrid() || !sess.tokenizer->is_general_bpe()) {
        return true;
    }

    sess.nl_toks = sess.tokenizer->encode("\n");
    sess.punct_ids.clear();
    sess.punct_ids.push_back(sess.root_id);
    for (const char *p : {"，", "。", "？", "！", "；", "：", "、", ",", ".", "\n", "”", "）"}) {
        auto ids = sess.tokenizer->encode(p);
        if (ids.size() == 1 &&
            std::find(sess.punct_ids.begin(), sess.punct_ids.end(), ids[0]) == sess.punct_ids.end()) {
            sess.punct_ids.push_back(ids[0]);
        }
    }

    std::unordered_map<char32_t, std::vector<std::string>> char_codes;
    if (!charmap_path.empty()) {
        std::ifstream cm_in(charmap_path);
        std::string line;
        while (std::getline(cm_in, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            auto tab = line.find('\t');
            if (tab != 2) continue;
            std::string code = line.substr(0, 2);
            auto &alist = sess.allowed[code];
            for (char32_t c : utf8_to_u32(line.substr(tab + 1))) {
                if (!sess.is_rare(code, c)) alist.emplace_back(0, c);
                if (!sess.is_rare(code, c) || sess.is_wr_attested(code, c)) {
                    char_codes[c].push_back(code);
                }
            }
        }
    }

    if (char_codes.empty()) {
        return true;
    }

    // 1. Build `code_lex` from `lexicon` (exact match to nova_lm.cc:500-545)
    if (!sess.lexicon.empty() && sess.lexicon_log_total > 0.0) {
        for (const auto &[w, cnt] : sess.lexicon) {
            if (w.size() < 2 || w.size() > 4 || cnt == 0) continue;
            float lp = static_cast<float>(std::log(static_cast<double>(cnt)) - sess.lexicon_log_total);
            if (lp < -14.5f) continue;
            auto wit = sess.word_readings.find(w);
            if (wit != sess.word_readings.end()) {
                for (const auto &cseq : wit->second) {
                    sess.code_lex[cseq].emplace_back(lp, w);
                }
            } else {
                std::vector<std::string> cseqs{""};
                bool ok = true;
                for (char32_t ch : w) {
                    auto cit = char_codes.find(ch);
                    if (cit == char_codes.end() || cit->second.empty()) {
                        ok = false;
                        break;
                    }
                    if (cit->second.size() == 1) {
                        for (auto &s : cseqs) s += cit->second[0];
                    } else if (cseqs.size() * cit->second.size() <= 8) {
                        std::vector<std::string> nxt;
                        nxt.reserve(cseqs.size() * cit->second.size());
                        for (const auto &s : cseqs) {
                            for (const auto &c : cit->second) nxt.push_back(s + c);
                        }
                        cseqs.swap(nxt);
                    } else {
                        for (auto &s : cseqs) s += cit->second[0];
                    }
                }
                if (ok) {
                    for (const auto &cseq : cseqs) {
                        sess.code_lex[cseq].emplace_back(lp, w);
                    }
                }
            }
        }
        for (auto &[k, v] : sess.code_lex) {
            std::sort(v.begin(), v.end(),
                      [](const auto &a, const auto &b) { return a.first > b.first; });
            std::vector<std::pair<float, std::u32string>> dedup;
            for (auto &item : v) {
                bool dup = false;
                for (const auto &d : dedup) {
                    if (d.second == item.second) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    dedup.push_back(std::move(item));
                    if (dedup.size() == 4) break;
                }
            }
            v.swap(dedup);
        }
    }

    // 2. GPT-2 byte-level unicode -> raw UTF-8 decoder (exact match to nova_lm.cc:546-562)
    std::unordered_map<char32_t, unsigned char> u2b;
    {
        std::vector<int> bs;
        bs.reserve(256);
        for (int b = '!'; b <= '~'; ++b) bs.push_back(b);
        for (int b = 0xA1; b <= 0xAC; ++b) bs.push_back(b);
        for (int b = 0xAE; b <= 0xFF; ++b) bs.push_back(b);
        std::vector<int> cs = bs;
        int n = 0;
        for (int b = 0; b < 256; ++b) {
            if (std::find(bs.begin(), bs.end(), b) == bs.end()) {
                bs.push_back(b);
                cs.push_back(256 + n++);
            }
        }
        for (size_t i = 0; i < bs.size(); ++i) {
            u2b[static_cast<char32_t>(cs[i])] = static_cast<unsigned char>(bs[i]);
        }
    }

    // 3. Index pure-Han single BPE tokens (1..6 chars) into `zrm_to_toks` (nova_lm.cc:566-621)
    std::unordered_set<std::u32string> single_tok_words;
    const auto &btoks = sess.lm.tokens();
    for (int tid = 0; tid < static_cast<int>(btoks.size()); ++tid) {
        std::u32string cps = utf8_to_u32(btoks[tid]);
        std::string bytes;
        bytes.reserve(cps.size());
        bool byte_ok = !cps.empty();
        for (char32_t cp : cps) {
            auto it = u2b.find(cp);
            if (it == u2b.end()) {
                byte_ok = false;
                break;
            }
            bytes.push_back(static_cast<char>(it->second));
        }
        if (!byte_ok || bytes.empty()) continue;
        std::u32string u = utf8_to_u32(bytes);
        if (u.empty() || u.size() > 6) continue;
        bool all_han = true;
        for (char32_t ch : u) {
            if (!is_bpe_han(ch)) {
                all_han = false;
                break;
            }
        }
        if (!all_han) continue;
        auto enc = sess.tokenizer->encode(bytes);
        if (enc.size() != 1 || enc[0] != tid) continue;
        if (u.size() == 1) {
            auto cit = char_codes.find(u[0]);
            if (cit == char_codes.end()) continue;
            for (const auto &code : cit->second) {
                sess.zrm_to_toks[code].push_back({tid, u, 0.70f * sess.reading_lp(code, u[0])});
            }
        } else {
            single_tok_words.insert(u);
            auto wit = sess.word_readings.find(u);
            if (wit != sess.word_readings.end()) {
                for (const auto &cseq : wit->second) {
                    sess.zrm_to_toks[cseq].push_back({tid, u, 0.0f});
                }
            } else {
                std::vector<std::string> cseqs{""};
                bool ok = true;
                for (char32_t ch : u) {
                    auto cit = char_codes.find(ch);
                    if (cit == char_codes.end() || cit->second.empty()) {
                        ok = false;
                        break;
                    }
                    if (cit->second.size() == 1) {
                        for (auto &cs : cseqs) cs += cit->second[0];
                    } else if (cseqs.size() * cit->second.size() <= 8) {
                        std::vector<std::string> nxt;
                        nxt.reserve(cseqs.size() * cit->second.size());
                        for (const auto &cs : cseqs) {
                            for (const auto &c : cit->second) nxt.push_back(cs + c);
                        }
                        cseqs.swap(nxt);
                    } else {
                        for (auto &cs : cseqs) cs += cit->second[0];
                    }
                }
                if (ok) {
                    for (const auto &cseq : cseqs) {
                        sess.zrm_to_toks[cseq].push_back({tid, u, 0.0f});
                    }
                }
            }
        }
    }

    // 4. Build `zrm_to_lex_jumps` (exact match to nova_lm.cc:622-633)
    for (const auto &[cseq, vec] : sess.code_lex) {
        if (cseq.size() < 4 || cseq.size() > 8) continue;
        for (const auto &[lp, w] : vec) {
            if (single_tok_words.count(w)) continue;
            auto ids = sess.tokenizer->encode(u32_to_utf8(w));
            if (ids.size() >= 2 && ids.size() <= 4) {
                sess.zrm_to_lex_jumps[cseq].push_back({w, std::move(ids), lp});
                if (sess.zrm_to_lex_jumps[cseq].size() == 3) break;
            }
        }
    }

    if (!sess.zrm_to_toks.empty()) {
        sess.bpe_v3 = true;
    }

    LOGI("Initialized general BPE tables: bpe_v3=%d, zrm_to_toks=%zu, code_lex=%zu, lex_jumps=%zu, punct_ids=%zu",
         sess.bpe_v3 ? 1 : 0, sess.zrm_to_toks.size(), sess.code_lex.size(),
         sess.zrm_to_lex_jumps.size(), sess.punct_ids.size());
    return true;
}

// Exact desktop nova_lm.cc:638-673 character-level / mixed-BPE setup.
bool init_char_model_tables(NativeLmSession &sess, const std::string &charmap_path) {
    sess.vocab.clear();
    sess.allowed.clear();
    sess.punct_ids.clear();

    const auto &toks = sess.lm.tokens();
    for (int i = 0; i < static_cast<int>(toks.size()); ++i) {
        std::u32string t = utf8_to_u32(toks[i]);
        if (toks[i] == "[CLS]") {
            sess.root_id = i;
        } else if (toks[i] == "[UNK]") {
            sess.unk_id = i;
        } else {
            if (toks[i] == "[SEP]" || toks[i] == "<|endoftext|>") {
                sess.punct_ids.push_back(i);
            }
            if (t.size() == 1) {
                sess.vocab.emplace(t[0], i);
            }
        }
    }
    for (char32_t pc : {U'，', U'。', U'？', U'！', U'；', U'：', U'、', U',', U'.', U'”', U'）'}) {
        auto it = sess.vocab.find(pc);
        if (it != sess.vocab.end() &&
            std::find(sess.punct_ids.begin(), sess.punct_ids.end(), it->second) == sess.punct_ids.end()) {
            sess.punct_ids.push_back(it->second);
        }
    }

    sess.root_id = nova_lm::context_helpers::root_token(*sess.tokenizer, sess.lm.arch() != "gpt2");
    if (sess.unk_id < 0) {
        sess.unk_id = sess.tokenizer->unknown_token_id();
    }
    if (sess.unk_id < 0 || sess.unk_id >= static_cast<int>(toks.size())) {
        LOGE("Invalid unk_id=%d for char model", sess.unk_id);
        return false;
    }

    if (!charmap_path.empty()) {
        std::ifstream in(charmap_path);
        if (!in.is_open()) {
            LOGE("Cannot open charmap: %s", charmap_path.c_str());
            return true;
        }
        std::string line;
        size_t total_pairs = 0;
        while (std::getline(in, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            auto tab = line.find('\t');
            if (tab != 2) continue;
            std::string code = line.substr(0, 2);
            auto &list = sess.allowed[code];
            for (char32_t c : utf8_to_u32(line.substr(tab + 1))) {
                auto it = sess.vocab.find(c);
                if (it != sess.vocab.end() && !sess.is_rare(code, c)) {
                    list.emplace_back(it->second, c);
                    ++total_pairs;
                }
            }
        }
        LOGI("Loaded charmap %s: syllables=%zu, char_tokens=%zu",
             charmap_path.c_str(), sess.allowed.size(), total_pairs);
    }
    return true;
}

// Exact desktop nova_lm.cc:2789-2844 prepare() context prefill.
bool ensure_context_prefilled(NativeLmSession &sess, const std::string &ctx_utf8) {
    std::u32string raw_history = utf8_to_u32(ctx_utf8);
    std::u32string norm_history = nova_lm::context_helpers::normalize_history(raw_history, true);

    std::vector<int> want;
    want.push_back(sess.root_id);

    const int eff_cap = std::min(sess.lm.max_pos(), std::min(sess.tree_cap, 2048));
    const size_t budget = static_cast<size_t>(std::max(0, eff_cap - 129));

    if (sess.bpe_v3) {
        for (int t : sess.nl_toks) want.push_back(t);
        std::u32string trimmed = norm_history;
        while (!trimmed.empty() && trimmed.back() == U' ') trimmed.pop_back();
        const size_t bpe_chars = std::max(kContextChars, kBpeV3ContextChars);
        auto ids = nova_lm::context_helpers::context_tokens(*sess.tokenizer, trimmed, bpe_chars, budget, false);
        want.insert(want.end(), ids.begin(), ids.end());
    } else if (sess.general || sess.mixed_bpe) {
        auto ids = nova_lm::context_helpers::context_tokens(*sess.tokenizer, norm_history, kContextChars, budget, false);
        want.insert(want.end(), ids.begin(), ids.end());
    } else {
        auto text = nova_lm::context_helpers::trailing_history(norm_history, std::min(kContextChars, budget), false);
        for (char32_t c : text) want.push_back(sess.char_token(c));
    }

    if (sess.ctx_tail >= 0 && want == sess.cached_ctx_tokens) {
        return true;
    }

    sess.reset_tree();

    if (sess.lm.is_hybrid()) {
        if (!sess.lm.set_hybrid_context(want)) return false;
        sess.cached_ctx_tokens = std::move(want);
        sess.ctx_tail = static_cast<int>(sess.cached_ctx_tokens.size()) - 1;
        return true;
    }

    sess.lm.truncate(0);
    int tail = -1;
    for (int tok : want) {
        tail = sess.lm.add(tail, tok);
        if (tail < 0) return false;
    }
    sess.lm.flush(true);

    sess.cached_ctx_tokens = std::move(want);
    sess.ctx_tail = tail;
    return true;
}

// Exact desktop nova_lm.cc:3494-3561 word_reading_penalty() for char-level / general rerank paths.
float word_reading_penalty(
    const NativeLmSession &sess,
    const std::u32string &s,
    const std::vector<char32_t> &pinned,
    const std::vector<std::string> &keys) {
    if (sess.word_readings.empty() || sess.lexicon.empty() || sess.lexicon_log_total <= 0.0 ||
        keys.size() != s.size() || s.size() < 2) {
        return 0.0f;
    }
    bool has_poly = false;
    for (size_t k = 0; k < s.size(); ++k) {
        bool in_word = k < pinned.size() && pinned[k] != U'\0' && pinned[k] == s[k];
        if (!in_word && keys[k].size() == 2 && sess.polyphone_chars.count(s[k]) > 0) {
            has_poly = true;
            break;
        }
    }
    if (!has_poly) return 0.0f;

    const size_t n = s.size();
    std::vector<double> dp(n + 1, -1e30);
    std::vector<size_t> prev(n + 1, 0);
    dp[0] = 0.0;
    for (size_t i = 0; i < n; ++i) {
        if (dp[i] < -1e29) continue;
        const size_t limit = std::min(n, i + static_cast<size_t>(4));
        for (size_t j = i + 1; j <= limit; ++j) {
            auto it = sess.lexicon.find(s.substr(i, j - i));
            double w = (it != sess.lexicon.end())
                           ? (std::log(static_cast<double>(it->second)) - sess.lexicon_log_total)
                           : (j == i + 1 ? -sess.lexicon_log_total : -1e30);
            if (w < -1e29) continue;
            if (dp[i] + w > dp[j]) {
                dp[j] = dp[i] + w;
                prev[j] = i;
            }
        }
    }

    float penalty = 0.0f;
    for (size_t j = n; j > 0;) {
        size_t i = prev[j];
        if (j - i >= 2) {
            bool all_typed = true;
            bool all_in_word = true;
            for (size_t k = i; k < j; ++k) {
                if (keys[k].size() != 2) {
                    all_typed = false;
                    break;
                }
                if (!(k < pinned.size() && pinned[k] != U'\0' && pinned[k] == s[k])) {
                    all_in_word = false;
                }
            }
            if (all_typed && !all_in_word) {
                auto it = sess.word_readings.find(s.substr(i, j - i));
                if (it != sess.word_readings.end()) {
                    bool matched = false;
                    for (const std::string &vc : it->second) {
                        if (vc.size() != (j - i) * 2) continue;
                        bool ok = true;
                        for (size_t k = i; k < j; ++k) {
                            if (keys[k] != vc.substr((k - i) * 2, 2)) {
                                ok = false;
                                break;
                            }
                        }
                        if (ok) {
                            matched = true;
                            break;
                        }
                    }
                    if (!matched) penalty += kUnseenPenalty;
                }
            }
        }
        j = i;
    }
    return penalty;
}

// Exact desktop nova_lm.cc:3662-4099 Single-Model Native BPE + Lexicon-Guided Beam Search v3.
bool run_bpe_v3(
    NativeLmSession &sess,
    const std::vector<std::string> &keys,
    const std::vector<char32_t> &pinned,
    const std::vector<std::u32string> &extra_cands,
    int beam_w,
    std::unordered_map<std::u32string, float> *out_scored,
    std::u32string *out_winner,
    bool *tree_full) {
    *tree_full = false;
    const size_t n_syl = keys.size();
    if (!sess.bpe_v3 || n_syl == 0 || sess.ctx_tail < 0) return false;

    const int BEAM = std::max(4, std::min(beam_w, 12));
    const int PROT_SLOTS = 4;
    const int MAX_GRAFTS = 20;
    const bool is_ultra = sess.lm.d_model() > 1024;
    const float EOS_W = is_ultra ? 0.35f : 0.275f;
    const float W_RD = is_ultra ? 0.80f : 0.85f;
    const float W_LEX = 0.06f;
    const float W_NW = is_ultra ? 0.00f : 0.20f;
    const float WR_MISMATCH_PEN = 4.5f;

    std::vector<std::string> raw_codes(n_syl);
    for (size_t k = 0; k < n_syl; ++k) {
        raw_codes[k] = keys[k].size() >= 2 ? keys[k].substr(0, 2) : keys[k];
    }

    bool all_pinned = true;
    for (size_t k = 0; k < n_syl; ++k) {
        if (k >= pinned.size() || pinned[k] == U'\0') {
            all_pinned = false;
            break;
        }
    }

    auto span_matches_pin = [&](size_t i, const std::u32string &u) -> bool {
        for (size_t off = 0; off < u.size(); ++off) {
            if (i + off < pinned.size() && pinned[i + off] != U'\0' && pinned[i + off] != u[off]) {
                return false;
            }
        }
        return true;
    };

    std::string zrm;
    zrm.reserve(2 * n_syl);
    for (const auto &c : raw_codes) zrm += c;

    std::vector<std::u32string> cands;
    std::unordered_set<std::u32string> seen_c;
    auto add_c = [&](const std::u32string &s) {
        if (s.size() == n_syl && span_matches_pin(0, s) && seen_c.insert(s).second) {
            cands.push_back(s);
        }
    };

    if (!all_pinned) {
        std::vector<std::string> sigs(n_syl);
        for (size_t k = 0; k < n_syl; ++k) {
            std::string sg = raw_codes[k];
            if (k < pinned.size() && pinned[k] != U'\0') {
                sg += '#';
                sg += u32_to_utf8(std::u32string(1, pinned[k]));
            }
            sigs[k] = std::move(sg);
        }
        if (sess.bpe_last_beam < BEAM) {
            sess.bpe_saved_dp.clear();
            sess.bpe_step_sigs.clear();
        }
        sess.bpe_last_beam = BEAM;
        size_t lcp = 0;
        while (lcp < n_syl && lcp < sess.bpe_step_sigs.size() &&
               sigs[lcp] == sess.bpe_step_sigs[lcp] &&
               lcp + 1 < sess.bpe_saved_dp.size()) {
            ++lcp;
        }
        const size_t reuse = (lcp >= 6) ? (lcp - 5) : 0;

        auto expand_from = [&](size_t i,
                               const std::vector<BpeHyp> &src_vec,
                               const std::unordered_set<int> &prot_tids,
                               size_t min_dst,
                               std::vector<std::vector<BpeHyp>> &dp) {
            if (i < pinned.size() && pinned[i] != U'\0') {
                std::string p_u8 = u32_to_utf8(std::u32string(1, pinned[i]));
                auto enc = sess.tokenizer->encode(p_u8);
                if (enc.size() == 1 && i + 1 >= min_dst && i + 1 <= n_syl) {
                    int ptid = enc[0];
                    auto &dst = dp[i + 1];
                    for (const auto &h : src_vec) {
                        if (h.node < 0) continue;
                        dst.push_back({h.node, ptid, -1, h.text + std::u32string(1, pinned[i]),
                                       h.score + sess.lm.logp(h.node, ptid), false});
                    }
                    return;
                }
            }
            for (size_t L = 1; L <= 6 && i + L <= n_syl; ++L) {
                if (i + L < min_dst) continue;
                if (L == 1) {
                    auto it = sess.zrm_to_toks.find(raw_codes[i]);
                    if (it != sess.zrm_to_toks.end()) {
                        auto &dst = dp[i + 1];
                        for (size_t hi = 0; hi < src_vec.size(); ++hi) {
                            const auto &h = src_vec[hi];
                            if (h.node < 0) continue;
                            for (const auto &opt : it->second) {
                                if (!span_matches_pin(i, opt.text)) continue;
                                float sc = h.score + sess.lm.logp(h.node, opt.tid) + opt.rd_lp;
                                bool is_prot = (hi < 4 && !prot_tids.empty() && prot_tids.count(opt.tid) > 0);
                                dst.push_back({h.node, opt.tid, -1, h.text + opt.text, sc, is_prot});
                            }
                        }
                    }
                } else {
                    if (zrm.size() < 2 * (i + L)) continue;
                    auto it = sess.zrm_to_toks.find(zrm.substr(2 * i, 2 * L));
                    if (it == sess.zrm_to_toks.end()) continue;
                    auto &dst = dp[i + L];
                    for (size_t hi = 0; hi < src_vec.size(); ++hi) {
                        const auto &h = src_vec[hi];
                        if (h.node < 0) continue;
                        for (const auto &opt : it->second) {
                            if (!span_matches_pin(i, opt.text)) continue;
                            float sc = h.score + sess.lm.logp(h.node, opt.tid) + opt.rd_lp;
                            bool is_prot = (hi < 4 && !prot_tids.empty() && prot_tids.count(opt.tid) > 0);
                            dst.push_back({h.node, opt.tid, -1, h.text + opt.text, sc, is_prot});
                        }
                    }
                }
            }
        };

        auto prot_at = [&](size_t i) {
            std::unordered_set<int> prot_tids;
            if (zrm.size() == 2 * n_syl) {
                for (size_t L = 2; L <= 4 && i + L <= n_syl; ++L) {
                    auto it_lj = sess.zrm_to_lex_jumps.find(zrm.substr(2 * i, 2 * L));
                    if (it_lj == sess.zrm_to_lex_jumps.end()) continue;
                    for (const auto &lj : it_lj->second) {
                        if (!lj.tids.empty() && span_matches_pin(i, lj.text)) {
                            prot_tids.insert(lj.tids[0]);
                        }
                    }
                }
            }
            return prot_tids;
        };

        std::vector<std::vector<BpeHyp>> dp(n_syl + 1);
        if (reuse == 0) {
            dp[0].push_back({-1, -1, sess.ctx_tail, U"", 0.0f, false});
            sess.bpe_saved_dp.assign(1, dp[0]);
            sess.bpe_step_sigs.clear();
        } else {
            sess.bpe_saved_dp.resize(reuse + 1);
            sess.bpe_step_sigs.resize(reuse);
            dp[reuse] = sess.bpe_saved_dp[reuse];
            size_t start_replay = reuse > 6 ? reuse - 6 : 0;
            for (size_t r = start_replay; r < reuse; ++r) {
                expand_from(r, sess.bpe_saved_dp[r], prot_at(r), reuse + 1, dp);
            }
        }

        for (size_t i = reuse; i < n_syl; ++i) {
            if (i > reuse) {
                auto &vec = dp[i];
                std::sort(vec.begin(), vec.end(),
                          [](const BpeHyp &a, const BpeHyp &b) { return a.score > b.score; });
                std::vector<BpeHyp> pruned;
                std::unordered_set<std::u32string> seen_txt;
                int n_prot = 0;
                for (auto &h : vec) {
                    if (seen_txt.count(h.text)) continue;
                    if (static_cast<int>(pruned.size()) < BEAM) {
                        seen_txt.insert(h.text);
                        pruned.push_back(std::move(h));
                    } else if (h.prot && n_prot < PROT_SLOTS) {
                        seen_txt.insert(h.text);
                        pruned.push_back(std::move(h));
                        n_prot++;
                    }
                    if (static_cast<int>(pruned.size()) >= BEAM + PROT_SLOTS) break;
                }
                vec.swap(pruned);
                bool any_added = false;
                for (auto &h : vec) {
                    if (h.node < 0 && h.parent_node >= 0) {
                        int ch = sess.token_prefixes.child(h.parent_node, h.last_tid);
                        if (ch >= 0) {
                            h.node = ch;
                        } else {
                            std::vector<nova_lm::context_helpers::Piece> ps{{h.last_tid, 0, 0}};
                            h.node = sess.token_prefixes.add(sess.lm, h.parent_node, ps);
                            if (h.node < 0) {
                                *tree_full = true;
                                return false;
                            }
                            any_added = true;
                        }
                    }
                }
                if (any_added) sess.lm.flush(false);
                if (sess.bpe_saved_dp.size() == i) {
                    sess.bpe_saved_dp.push_back(vec);
                    sess.bpe_step_sigs.push_back(sigs[i - 1]);
                }
            }
            if (dp[i].empty()) continue;

            expand_from(i, dp[i], prot_at(i), i + 1, dp);

            for (size_t L = 1; L <= 6 && i + L <= n_syl; ++L) {
                auto &dst = dp[i + L];
                if (static_cast<int>(dst.size()) > BEAM * 6) {
                    std::sort(dst.begin(), dst.end(), [](const BpeHyp &a, const BpeHyp &b) {
                        if (a.prot != b.prot) return a.prot > b.prot;
                        return a.score > b.score;
                    });
                    std::vector<BpeHyp> kept;
                    kept.reserve(static_cast<size_t>(BEAM * 4));
                    int np = 0;
                    std::vector<BpeHyp> rest;
                    for (auto &h : dst) {
                        if (h.prot && np < PROT_SLOTS * 3) {
                            kept.push_back(std::move(h));
                            np++;
                        } else {
                            rest.push_back(std::move(h));
                        }
                    }
                    if (static_cast<int>(rest.size()) > BEAM * 3) {
                        std::nth_element(rest.begin(), rest.begin() + BEAM * 3, rest.end(),
                                         [](const BpeHyp &a, const BpeHyp &b) { return a.score > b.score; });
                        rest.resize(static_cast<size_t>(BEAM * 3));
                    }
                    for (auto &h : rest) kept.push_back(std::move(h));
                    dst.swap(kept);
                }
            }
        }

        auto &fin = dp[n_syl];
        std::sort(fin.begin(), fin.end(),
                  [](const BpeHyp &a, const BpeHyp &b) { return a.score > b.score; });
        for (const auto &h : fin) {
            add_c(h.text);
            if (static_cast<int>(cands.size()) >= std::max(BEAM, 16)) break;
        }

        // 1-span lexicon word grafts (`L=2..4`) on top-3 beam survivors (exact match to nova_lm.cc:3919-3945)
        if (!cands.empty() && zrm.size() == 2 * n_syl) {
            struct Graft {
                float lp;
                std::u32string s;
            };
            std::vector<Graft> grafts;
            size_t n_base = std::min(static_cast<size_t>(3), cands.size());
            for (size_t bi = 0; bi < n_base; ++bi) {
                const std::u32string &base = cands[bi];
                for (size_t i = 0; i < n_syl; ++i) {
                    for (size_t L = 2; L <= 4 && i + L <= n_syl; ++L) {
                        auto it = sess.code_lex.find(zrm.substr(2 * i, 2 * L));
                        if (it == sess.code_lex.end()) continue;
                        std::u32string cur = base.substr(i, L);
                        for (const auto &[lp, w] : it->second) {
                            if (w != cur && span_matches_pin(i, w)) {
                                grafts.push_back({lp - 1.0f * static_cast<float>(bi),
                                                  base.substr(0, i) + w + base.substr(i + L)});
                            }
                        }
                    }
                }
            }
            std::sort(grafts.begin(), grafts.end(),
                      [](const Graft &a, const Graft &b) { return a.lp > b.lp; });
            int added_g = 0;
            for (const auto &g : grafts) {
                if (added_g >= MAX_GRAFTS) break;
                size_t prev_sz = cands.size();
                add_c(g.s);
                if (cands.size() > prev_sz) added_g++;
            }
        }
    }

    // Always include upstream Stage-1 top, sentences, `de` variants, and block alternatives.
    for (const auto &s : extra_cands) add_c(s);
    if (cands.empty()) return false;

    // Exact canonical BPE + clause-end EOS + dictionary rescore in ONE shared-prefix tree flush!
    std::vector<const std::vector<int> *> seqs;
    seqs.reserve(cands.size());
    bool any_new_nodes = false;
    for (const auto &c : cands) {
        const auto &ids = sess.get_general_tokens(c);
        std::vector<nova_lm::context_helpers::Piece> ps;
        ps.reserve(ids.size());
        for (int id : ids) ps.push_back({id, 0, 0});
        int prev_lm_sz = sess.lm.size();
        int en = ps.empty() ? sess.ctx_tail : sess.token_prefixes.add(sess.lm, sess.ctx_tail, ps);
        if (en < 0) {
            *tree_full = true;
            return false;
        }
        if (sess.lm.size() > prev_lm_sz) any_new_nodes = true;
        seqs.push_back(&ids);
    }
    if (any_new_nodes) sess.lm.flush(false);

    auto word_ok = [&](const std::u32string &w, size_t pos) -> bool {
        bool has_poly = false;
        for (char32_t ch : w) {
            if (sess.polyphone_chars.count(ch)) {
                has_poly = true;
                break;
            }
        }
        if (!has_poly) return true;
        auto it = sess.word_readings.find(w);
        if (it == sess.word_readings.end()) return true;
        for (const std::string &vc : it->second) {
            if (vc.size() != 2 * w.size()) continue;
            bool ok = true;
            for (size_t k = 0; k < w.size(); ++k) {
                bool is_pin = (pos + k < pinned.size() && pinned[pos + k] != U'\0');
                if (!is_pin && raw_codes[pos + k] != vc.substr(2 * k, 2)) {
                    ok = false;
                    break;
                }
            }
            if (ok) return true;
        }
        return false;
    };

    const std::u32string top = (!extra_cands.empty() && extra_cands[0].size() == n_syl)
                                   ? extra_cands[0]
                                   : std::u32string();

    float best_sc = -INFINITY;
    std::u32string best_c = top;
    out_scored->clear();
    out_scored->reserve(cands.size());

    for (size_t ci = 0; ci < cands.size(); ++ci) {
        const auto &ids = *seqs[ci];
        if (ids.empty()) continue;
        int nd = sess.ctx_tail;
        float s2 = 0.0f;
        bool ok = true;
        for (int id : ids) {
            s2 += sess.lm.logp(nd, id);
            nd = sess.token_prefixes.child(nd, id);
            if (nd < 0) {
                ok = false;
                break;
            }
        }
        if (!ok) continue;

        float eos_lp = 0.0f;
        if (!sess.punct_ids.empty()) {
            float mx = -1e30f;
            std::vector<float> plps(sess.punct_ids.size());
            for (size_t pi = 0; pi < sess.punct_ids.size(); ++pi) {
                plps[pi] = sess.lm.logp(nd, sess.punct_ids[pi]);
                if (plps[pi] > mx) mx = plps[pi];
            }
            double z_e = 0.0;
            for (float v : plps) z_e += std::exp(static_cast<double>(v - mx));
            eos_lp = mx + static_cast<float>(std::log(z_e));
        }

        float lex_lp = 0.0f;
        int nw = static_cast<int>(n_syl);
        float wr_pen = 0.0f;
        float rd_single = 0.0f;
        if (!sess.lexicon.empty() && sess.lexicon_log_total > 0.0) {
            std::vector<double> ldp(n_syl + 1, -1e30);
            std::vector<int> wcnt(n_syl + 1, 0);
            std::vector<size_t> prev(n_syl + 1, 0);
            ldp[0] = 0.0;
            for (size_t i = 0; i < n_syl; ++i) {
                if (ldp[i] < -1e29) continue;
                for (size_t j = i + 1; j <= std::min(n_syl, i + static_cast<size_t>(4)); ++j) {
                    auto it = sess.lexicon.find(cands[ci].substr(i, j - i));
                    double w = (it != sess.lexicon.end())
                                   ? (std::log(static_cast<double>(it->second)) - sess.lexicon_log_total)
                                   : (j == i + 1 ? -sess.lexicon_log_total - 2.0 : -1e30);
                    if (w > -1e29 && ldp[i] + w > ldp[j]) {
                        ldp[j] = ldp[i] + w;
                        wcnt[j] = wcnt[i] + 1;
                        prev[j] = i;
                    }
                }
            }
            lex_lp = static_cast<float>(ldp[n_syl]);
            nw = wcnt[n_syl];
            for (size_t j = n_syl; j > 0;) {
                size_t i = prev[j];
                if (j - i >= 2) {
                    bool any_unpinned = false;
                    for (size_t k = i; k < j; ++k) {
                        if (k >= pinned.size() || pinned[k] == U'\0') any_unpinned = true;
                    }
                    if (any_unpinned && !word_ok(cands[ci].substr(i, j - i), i)) {
                        wr_pen -= WR_MISMATCH_PEN;
                    }
                } else if (i >= pinned.size() || pinned[i] == U'\0') {
                    rd_single += sess.reading_lp(raw_codes[i], cands[ci][i]);
                    if (sess.is_rare(raw_codes[i], cands[ci][i]) &&
                        !sess.is_wr_attested(raw_codes[i], cands[ci][i])) {
                        wr_pen -= 12.0f;
                    }
                }
                j = i;
            }
        }

        float sc = s2 + EOS_W * eos_lp + W_RD * (rd_single + wr_pen) +
                   W_LEX * lex_lp - W_NW * static_cast<float>(nw);
        out_scored->emplace(cands[ci], sc);
        if (sc > best_sc) {
            best_sc = sc;
            best_c = cands[ci];
        }
    }

    if (out_scored->empty()) return false;

    // Keep sentence-final `de` as `的` while right context has not yet been typed (nova_lm.cc:4091-4096)
    const bool back_pinned = !pinned.empty() && pinned.back() != U'\0';
    if (!best_c.empty() && !back_pinned && raw_codes.back() == "de" &&
        !top.empty() && top.back() == U'的' &&
        (best_c.back() == U'地' || best_c.back() == U'得')) {
        std::u32string fixed_de = best_c;
        fixed_de.back() = U'的';
        if (out_scored->count(fixed_de)) best_c = std::move(fixed_de);
    }

    *out_winner = std::move(best_c);
    return true;
}

jobjectArray to_jstring_array(JNIEnv *env, const std::vector<std::string> &items) {
    jclass strClass = env->FindClass("java/lang/String");
    if (!strClass || env->ExceptionCheck()) {
        if (strClass) env->DeleteLocalRef(strClass);
        return nullptr;
    }
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(items.size()), strClass, nullptr);
    env->DeleteLocalRef(strClass);
    if (!out || env->ExceptionCheck()) return nullptr;
    for (size_t i = 0; i < items.size(); ++i) {
        jstring s = utf8_to_jstring(env, items[i]);
        if (!s || env->ExceptionCheck()) {
            if (s) env->DeleteLocalRef(s);
            env->DeleteLocalRef(out);
            return nullptr;
        }
        env->SetObjectArrayElement(out, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return out;
}

jobjectArray run_beam_and_score_internal(
    JNIEnv *env,
    jlong handle,
    jstring jContextBefore,
    jobjectArray jZrmCodes,
    jobjectArray jLockedChars,
    jobjectArray jExtraCandidates,
    jint beamWidth) {
    if (handle == 0 || !jZrmCodes) return nullptr;
    const jsize m = env->GetArrayLength(jZrmCodes);
    if (m <= 0) return nullptr;

    auto *sess = reinterpret_cast<NativeLmSession *>(handle);
    // General BPE (`bpe_v3`) models run full syllable-synchronous multi-token BPE beam search;
    // only hybrid models or non-bpe_v3 general models fall back to nativeScoreCandidates.
    if (!sess->bpe_v3 && (sess->lm.is_hybrid() || sess->general || sess->allowed.empty())) {
        return nullptr;
    }

    std::string ctx_utf8 = jstring_to_utf8(env, jContextBefore);
    std::vector<std::string> codes(static_cast<size_t>(m));
    std::vector<char32_t> pinned(static_cast<size_t>(m), U'\0');
    const jsize locked_len = jLockedChars ? env->GetArrayLength(jLockedChars) : 0;
    for (jsize i = 0; i < m; ++i) {
        auto jc = static_cast<jstring>(env->GetObjectArrayElement(jZrmCodes, i));
        codes[i] = jstring_to_utf8(env, jc);
        if (jc) env->DeleteLocalRef(jc);

        if (i < locked_len) {
            auto jl = static_cast<jstring>(env->GetObjectArrayElement(jLockedChars, i));
            std::string lstr = jstring_to_utf8(env, jl);
            if (jl) env->DeleteLocalRef(jl);
            if (!lstr.empty()) {
                auto u = utf8_to_u32(lstr);
                if (!u.empty()) pinned[i] = u[0];
            }
        }
    }

    std::vector<std::u32string> extra_cands;
    if (jExtraCandidates) {
        const jsize ec = env->GetArrayLength(jExtraCandidates);
        extra_cands.reserve(static_cast<size_t>(ec));
        for (jsize i = 0; i < ec; ++i) {
            auto js = static_cast<jstring>(env->GetObjectArrayElement(jExtraCandidates, i));
            std::string s = jstring_to_utf8(env, js);
            if (js) env->DeleteLocalRef(js);
            if (!s.empty()) {
                auto u = utf8_to_u32(s);
                if (!u.empty()) extra_cands.push_back(std::move(u));
            }
        }
    }

    std::vector<std::string> formatted_results;

    try {
        std::lock_guard<std::mutex> lock(sess->mu);
        if (!ensure_context_prefilled(*sess, ctx_utf8)) {
            return nullptr;
        }

        // ---- Path 1: General BPE (`bpe_v3`, Nova-1 Large / Ultra) ----
        if (sess->bpe_v3) {
            const size_t est_tokens = codes.size() * 3;
            if (est_tokens + sess->cached_ctx_tokens.size() + 2 > static_cast<size_t>(sess->lm.max_pos())) {
                return nullptr;
            }
            std::unordered_map<std::u32string, float> scored;
            std::u32string bpe_winner;
            bool bpe_applied = false;
            for (int attempt = 0;; ++attempt) {
                bool tree_full = false;
                if (run_bpe_v3(*sess, codes, pinned, extra_cands, static_cast<int>(beamWidth),
                               &scored, &bpe_winner, &tree_full)) {
                    bpe_applied = true;
                    break;
                }
                if (!tree_full || attempt > 0) break;
                sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
                sess->reset_tree();
            }
            if (!bpe_applied || scored.empty()) {
                return nullptr;
            }
            std::vector<std::pair<std::u32string, float>> ranked(scored.begin(), scored.end());
            std::sort(ranked.begin(), ranked.end(),
                      [&](const auto &a, const auto &b) {
                          if (a.second != b.second) return a.second > b.second;
                          return a.first == bpe_winner;
                      });
            // If sentence-final `de` rule selected `bpe_winner`, ensure it stays at index 0
            // without distorting softmax scores for other candidates.
            if (!bpe_winner.empty() && !ranked.empty() && ranked[0].first != bpe_winner) {
                auto it = std::find_if(ranked.begin(), ranked.end(),
                                       [&](const auto &kv) { return kv.first == bpe_winner; });
                if (it != ranked.end()) {
                    auto item = *it;
                    ranked.erase(it);
                    ranked.insert(ranked.begin(), std::move(item));
                }
            }
            formatted_results.reserve(ranked.size());
            for (const auto &kv : ranked) {
                formatted_results.push_back(u32_to_utf8(kv.first) + "\t" + std::to_string(kv.second));
            }
            return to_jstring_array(env, formatted_results);
        }

        // ---- Path 2: Character-level incremental prefix-tree beam search (Nova-1 Base / Lite) ----
        if (codes.size() + sess->cached_ctx_tokens.size() + 2 > static_cast<size_t>(sess->lm.max_pos())) {
            return nullptr;
        }

        const int B = std::max(4, std::min(static_cast<int>(beamWidth), 32));
        const int tree_limit = sess->lm.cap();

        auto run_char_beam = [&]() -> bool {
            // 1. Find longest reusable prefix in cached beam steps (incremental KV-cache reuse!)
            size_t match = 0;
            while (match < sess->beam_steps.size() && match < codes.size()) {
                if (sess->beam_steps[match].code == codes[match] &&
                    sess->beam_steps[match].locked_char == pinned[match]) {
                    ++match;
                } else {
                    break;
                }
            }

            const int needed_estimate = static_cast<int>((codes.size() - match) * B);
            const int keep_tree_size = match == 0
                ? static_cast<int>(sess->cached_ctx_tokens.size())
                : sess->beam_steps[match - 1].tree_size_after;

            if (keep_tree_size + needed_estimate + 16 >= tree_limit) {
                match = 0;
                sess->beam_steps.clear();
                sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
            } else {
                sess->beam_steps.resize(match);
                sess->lm.truncate(keep_tree_size);
            }

            std::vector<BeamHyp> active;
            if (match == 0) {
                active.push_back({sess->ctx_tail, 0.0f, U""});
            } else {
                active = sess->beam_steps.back().beams;
            }

            // 2. Step forward ONLY for the new syllables `match .. m-1`
            for (size_t step = match; step < codes.size(); ++step) {
                const std::string &code = codes[step];
                const char32_t pin = pinned[step];

                std::vector<std::pair<int, char32_t>> step_allowed;
                if (pin != U'\0') {
                    int tid = sess->char_token(pin);
                    if (tid >= 0 && tid < sess->lm.vocab_size()) {
                        step_allowed.emplace_back(tid, pin);
                    }
                }
                if (step_allowed.empty()) {
                    auto it = sess->allowed.find(code);
                    if (it != sess->allowed.end()) {
                        step_allowed = it->second;
                    }
                }
                if (step_allowed.empty()) {
                    sess->beam_steps.clear();
                    sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
                    return false;
                }

                struct Proposal {
                    int parent_node;
                    int tok_id;
                    float score;
                    std::u32string text;
                };
                std::vector<Proposal> proposals;
                proposals.reserve(active.size() * std::min<size_t>(step_allowed.size(), static_cast<size_t>(B)));

                for (const auto &hyp : active) {
                    std::vector<std::pair<float, size_t>> local_top;
                    local_top.reserve(step_allowed.size());
                    for (size_t a = 0; a < step_allowed.size(); ++a) {
                        float lp = sess->lm.logp(hyp.node, step_allowed[a].first);
                        if (pin == U'\0') {
                            lp += kReadingWeight * sess->reading_lp(code, step_allowed[a].second);
                        }
                        local_top.emplace_back(lp, a);
                    }
                    const size_t k_local = std::min<size_t>(local_top.size(), static_cast<size_t>(B));
                    std::partial_sort(local_top.begin(), local_top.begin() + k_local, local_top.end(),
                                      [](const auto &x, const auto &y) { return x.first > y.first; });
                    for (size_t k = 0; k < k_local; ++k) {
                        const auto &[lp, aidx] = local_top[k];
                        std::u32string next_txt = hyp.text;
                        next_txt.push_back(step_allowed[aidx].second);
                        proposals.push_back({
                            hyp.node,
                            step_allowed[aidx].first,
                            hyp.score + lp,
                            std::move(next_txt)
                        });
                    }
                }

                if (proposals.empty()) return false;

                std::sort(proposals.begin(), proposals.end(),
                          [](const Proposal &a, const Proposal &b) { return a.score > b.score; });

                std::vector<BeamHyp> next_beams;
                next_beams.reserve(static_cast<size_t>(B));
                const bool is_last_step = (step + 1 == codes.size());

                for (const auto &p : proposals) {
                    bool dup = false;
                    for (const auto &nb : next_beams) {
                        if (nb.text == p.text) {
                            dup = true;
                            break;
                        }
                    }
                    if (dup) continue;

                    int child = sess->lm.add(p.parent_node, p.tok_id);
                    if (child < 0) {
                        if (is_last_step) {
                            next_beams.push_back({p.parent_node, p.score, p.text});
                        } else {
                            break;
                        }
                    } else {
                        next_beams.push_back({child, p.score, p.text});
                    }
                    if (static_cast<int>(next_beams.size()) >= B) break;
                }

                if (next_beams.empty()) {
                    sess->beam_steps.clear();
                    sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
                    return false;
                }

                sess->lm.flush(false);
                active = std::move(next_beams);
                sess->beam_steps.push_back({code, pin, sess->lm.size(), active});
            }

            // Merge beam results + scored Stage-1 / `de` candidates with exact desktop word_reading_penalty
            std::unordered_map<std::u32string, float> merged_scores;
            merged_scores.reserve(active.size() + extra_cands.size());
            for (const auto &h : active) {
                float total = h.score + word_reading_penalty(*sess, h.text, pinned, codes);
                auto it = merged_scores.find(h.text);
                if (it == merged_scores.end() || total > it->second) {
                    merged_scores[h.text] = total;
                }
            }

            if (!extra_cands.empty()) {
                const int beam_tree_end = sess->lm.size();
                std::vector<std::u32string> pending_extra;
                pending_extra.reserve(extra_cands.size());
                for (const auto &cand : extra_cands) {
                    if (cand.size() == codes.size() && merged_scores.count(cand) == 0) {
                        pending_extra.push_back(cand);
                    }
                }

                if (!pending_extra.empty()) {
                    nova_lm::context_helpers::TokenPrefixes tp;
                    std::vector<std::vector<int>> cand_toks;
                    cand_toks.reserve(pending_extra.size());

                    auto add_extras = [&]() -> bool {
                        tp.clear();
                        cand_toks.clear();
                        for (const auto &cand : pending_extra) {
                            std::vector<nova_lm::context_helpers::Piece> pieces;
                            std::vector<int> toks;
                            pieces.reserve(cand.size() > 0 ? cand.size() - 1 : 0);
                            toks.reserve(cand.size());
                            for (size_t k = 0; k < cand.size(); ++k) {
                                int tid = sess->char_token(cand[k]);
                                if (tid < 0 || tid >= sess->lm.vocab_size()) {
                                    tid = sess->unk_id;
                                }
                                toks.push_back(tid);
                                if (k + 1 < cand.size()) {
                                    pieces.push_back({tid, 0, 0});
                                }
                            }
                            if (tp.add(sess->lm, sess->ctx_tail, pieces) < 0) {
                                return false;
                            }
                            cand_toks.push_back(std::move(toks));
                        }
                        return true;
                    };

                    bool fit_all = add_extras();
                    if (!fit_all) {
                        sess->beam_steps.clear();
                        sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
                        tp.clear();
                        cand_toks.clear();
                        for (const auto &cand : pending_extra) {
                            std::vector<nova_lm::context_helpers::Piece> pieces;
                            std::vector<int> toks;
                            pieces.reserve(cand.size() > 0 ? cand.size() - 1 : 0);
                            toks.reserve(cand.size());
                            for (size_t k = 0; k < cand.size(); ++k) {
                                int tid = sess->char_token(cand[k]);
                                if (tid < 0 || tid >= sess->lm.vocab_size()) {
                                    tid = sess->unk_id;
                                }
                                toks.push_back(tid);
                                if (k + 1 < cand.size()) {
                                    pieces.push_back({tid, 0, 0});
                                }
                            }
                            if (tp.add(sess->lm, sess->ctx_tail, pieces) < 0) break;
                            cand_toks.push_back(std::move(toks));
                        }
                    }

                    if (!cand_toks.empty()) {
                        sess->lm.flush(false);
                        for (size_t i = 0; i < cand_toks.size(); ++i) {
                            const auto &cand = pending_extra[i];
                            const auto &toks = cand_toks[i];
                            int parent = sess->ctx_tail;
                            float total = 0.0f;
                            bool ok = true;
                            for (size_t k = 0; k < toks.size(); ++k) {
                                if (parent < 0) {
                                    ok = false;
                                    break;
                                }
                                int tid = toks[k];
                                float lp = sess->lm.logp(parent, tid);
                                bool typed = (pinned[k] == U'\0') && codes[k].size() == 2;
                                bool unseen = (tid == sess->unk_id) && is_han_cp(cand[k]) && typed;
                                bool rare = typed && sess->is_rare(codes[k], cand[k]) &&
                                            !sess->is_wr_attested(codes[k], cand[k]);
                                total += (unseen || rare) ? std::min(lp, kUnseenPenalty) : lp;
                                if (typed) {
                                    total += kReadingWeight * sess->reading_lp(codes[k], cand[k]);
                                }
                                if (k + 1 < toks.size()) {
                                    parent = tp.child(parent, tid);
                                }
                            }
                            if (ok) {
                                total += word_reading_penalty(*sess, cand, pinned, codes);
                                merged_scores[cand] = total;
                            }
                        }
                    }

                    if (fit_all) {
                        sess->lm.truncate(beam_tree_end);
                    }
                }
            }

            std::vector<std::pair<std::u32string, float>> ranked(merged_scores.begin(), merged_scores.end());
            std::sort(ranked.begin(), ranked.end(),
                      [](const auto &a, const auto &b) { return a.second > b.second; });

            formatted_results.reserve(ranked.size());
            for (const auto &kv : ranked) {
                formatted_results.push_back(u32_to_utf8(kv.first) + "\t" + std::to_string(kv.second));
            }
            return !formatted_results.empty();
        };

        if (!run_char_beam()) {
            return nullptr;
        }
    } catch (const std::exception &e) {
        LOGE("Exception in nativeBeamDecode: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("Unknown exception in nativeBeamDecode");
        return nullptr;
    }

    return to_jstring_array(env, formatted_results);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeLoad(
    JNIEnv *env,
    jobject /*thiz*/,
    jstring jModelPath,
    jstring jCharmapPath,
    jstring jRarePath,
    jstring jLexiconPath,
    jstring jWordReadingsPath,
    jint threads,
    jint cap) {
    std::string path = jstring_to_utf8(env, jModelPath);
    std::string charmap_path = jstring_to_utf8(env, jCharmapPath);
    std::string rare_path = jstring_to_utf8(env, jRarePath);
    std::string lexicon_path = jstring_to_utf8(env, jLexiconPath);
    std::string word_readings_path = jstring_to_utf8(env, jWordReadingsPath);
    if (path.empty()) return 0;

    try {
        auto sess = std::make_unique<NativeLmSession>();
        sess->tokenizer = std::make_unique<nova_lm::MixedTokenizer>(path);
        sess->mixed_bpe = (sess->tokenizer->kind() == nova_lm::TokenizerKind::MixedAsciiBpe);

        load_lexicon_file(*sess, lexicon_path);
        load_rare_file(*sess, rare_path);
        load_word_readings_file(*sess, word_readings_path);

        const int safe_threads = std::max(1, std::min(static_cast<int>(threads), 8));
        const int safe_cap = std::max(256, std::min(static_cast<int>(cap), 4096));
        sess->tree_cap = safe_cap;

        if (!sess->lm.load(path, safe_threads, safe_cap, "", false, false, true, false)) {
            LOGE("TreeLM::load failed for %s", path.c_str());
            return 0;
        }

        sess->general = sess->lm.is_hybrid() || sess->tokenizer->is_general_bpe();
        const bool tables_ok = sess->general
            ? init_general_bpe_tables(*sess, charmap_path)
            : init_char_model_tables(*sess, charmap_path);
        if (!tables_ok) {
            LOGE("Failed initializing model tables for %s", path.c_str());
            return 0;
        }

        LOGI("Loaded Nova GGUF model: %s (arch=%s, layers=%d, d=%d, vocab=%d, general=%d, bpe_v3=%d, hybrid=%d, repacked=%d, cap=%d)",
             path.c_str(), sess->lm.arch().c_str(), sess->lm.n_layer(), sess->lm.d_model(),
             sess->lm.vocab_size(), sess->general ? 1 : 0, sess->bpe_v3 ? 1 : 0,
             sess->lm.is_hybrid() ? 1 : 0, sess->lm.repacked_count(), safe_cap);

        return reinterpret_cast<jlong>(sess.release());
    } catch (const std::exception &e) {
        LOGE("Exception loading model %s: %s", path.c_str(), e.what());
        return 0;
    } catch (...) {
        LOGE("Unknown exception loading model %s", path.c_str());
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeIsBpeV3(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (handle == 0) return JNI_FALSE;
    auto *sess = reinterpret_cast<NativeLmSession *>(handle);
    return sess->bpe_v3 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeBeamDecode(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong handle,
    jstring jContextBefore,
    jobjectArray jZrmCodes,
    jobjectArray jLockedChars,
    jint beamWidth) {
    return run_beam_and_score_internal(env, handle, jContextBefore, jZrmCodes, jLockedChars, nullptr, beamWidth);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeBeamDecodeWithCandidates(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong handle,
    jstring jContextBefore,
    jobjectArray jZrmCodes,
    jobjectArray jLockedChars,
    jobjectArray jExtraCandidates,
    jint beamWidth) {
    return run_beam_and_score_internal(env, handle, jContextBefore, jZrmCodes, jLockedChars, jExtraCandidates, beamWidth);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeScoreCandidates(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong handle,
    jstring jContextBefore,
    jobjectArray jCandidates) {
    if (handle == 0 || !jCandidates) return nullptr;
    const jsize n = env->GetArrayLength(jCandidates);
    if (n <= 0) return nullptr;

    auto *sess = reinterpret_cast<NativeLmSession *>(handle);
    std::string ctx_utf8 = jstring_to_utf8(env, jContextBefore);

    std::vector<std::string> cands;
    cands.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(jCandidates, i));
        cands.push_back(jstring_to_utf8(env, jstr));
        if (jstr) env->DeleteLocalRef(jstr);
    }

    std::vector<float> scores(static_cast<size_t>(n), -1e9f);

    try {
        std::lock_guard<std::mutex> lock(sess->mu);
        if (!ensure_context_prefilled(*sess, ctx_utf8)) {
            return nullptr;
        }

        if (sess->lm.is_hybrid()) {
            std::vector<std::vector<int>> batch;
            batch.reserve(cands.size());
            for (const auto &c : cands) {
                batch.push_back(sess->tokenizer->encode(c));
            }
            if (!sess->lm.score_hybrid_candidates(batch, &scores) || scores.size() != cands.size()) {
                return nullptr;
            }
        } else {
            sess->reset_tree();
            sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));

            nova_lm::context_helpers::TokenPrefixes tp;
            std::vector<std::vector<int>> seqs;
            seqs.reserve(cands.size());
            size_t fit = 0;

            for (const auto &c : cands) {
                auto ids = sess->tokenizer->encode(c);
                const size_t add_len = ids.size() > 1 ? ids.size() - 1 : 0;
                if (add_len > 0) {
                    std::vector<nova_lm::context_helpers::Piece> pieces;
                    pieces.reserve(add_len);
                    for (size_t k = 0; k < add_len; ++k) {
                        pieces.push_back({ids[k], 0, 0});
                    }
                    if (tp.add(sess->lm, sess->ctx_tail, pieces) < 0) {
                        break;
                    }
                }
                seqs.push_back(std::move(ids));
                ++fit;
            }

            if (fit == 0) return nullptr;
            sess->lm.flush(false);

            for (size_t i = 0; i < fit; ++i) {
                const auto &ids = seqs[i];
                if (ids.empty()) continue;
                int nd = sess->ctx_tail;
                float sum = 0.0f;
                bool ok = true;
                for (size_t k = 0; k < ids.size(); ++k) {
                    sum += sess->lm.logp(nd, ids[k]);
                    if (k + 1 < ids.size()) {
                        nd = tp.child(nd, ids[k]);
                        if (nd < 0) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (ok) {
                    scores[i] = sum;
                }
            }
        }
    } catch (const std::exception &e) {
        LOGE("Exception scoring candidates: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("Unknown exception scoring candidates");
        return nullptr;
    }

    jfloatArray out = env->NewFloatArray(n);
    if (!out || env->ExceptionCheck()) return nullptr;
    env->SetFloatArrayRegion(out, 0, n, scores.data());
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeDestroy(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (handle == 0) return;
    auto *sess = reinterpret_cast<NativeLmSession *>(handle);
    delete sess;
}
