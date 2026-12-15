#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "mixed_tokenizer.h"
#include "nova_context_helpers.h"
#include "tree_lm.h"

#define LOG_TAG "NovaLmJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct BeamHyp {
    int node = -1;
    float score = 0.0f;
    std::string text_utf8;
};

struct BeamStepCache {
    std::string code;
    std::string locked_char;
    int tree_size_after = 0;
    std::vector<BeamHyp> beams;
};

struct NativeLmSession {
    std::unique_ptr<nova_lm::MixedTokenizer> tokenizer;
    nova_lm::TreeLM lm;
    int root_id = -1;

    // 2-letter ZRM code -> list of (token_id, utf8_char) from Nova's official charmap.tsv
    std::unordered_map<std::string, std::vector<std::pair<int, std::string>>> charmap;

    // Cached context prefix in KV tree
    std::string cached_ctx_utf8;
    std::vector<int> cached_ctx_tokens;
    int ctx_tail = -1;

    // Incremental character-level beam search state (reused across keystrokes!)
    std::vector<BeamStepCache> beam_steps;

    std::mutex mu;
};

std::string jstring_to_utf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return {};
    const char *chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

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

void load_charmap_file(NativeLmSession &sess, const std::string &charmap_path) {
    sess.charmap.clear();
    if (charmap_path.empty()) return;
    std::ifstream in(charmap_path);
    if (!in.is_open()) {
        LOGE("Cannot open charmap: %s", charmap_path.c_str());
        return;
    }
    std::string line;
    size_t total_pairs = 0;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        auto tab = line.find('\t');
        if (tab == std::string::npos || tab != 2) continue;
        std::string code = line.substr(0, 2);
        std::string chars_str = line.substr(tab + 1);
        try {
            auto chars = nova_lm::utf8_chars(chars_str);
            std::vector<std::pair<int, std::string>> entries;
            entries.reserve(chars.size());
            for (const auto &ch : chars) {
                int tid = sess.tokenizer->token_id(ch);
                if (tid >= 0 && tid < sess.lm.vocab_size()) {
                    entries.emplace_back(tid, ch);
                }
            }
            if (!entries.empty()) {
                total_pairs += entries.size();
                sess.charmap.emplace(std::move(code), std::move(entries));
            }
        } catch (...) {
            continue;
        }
    }
    LOGI("Loaded charmap %s: %zu syllables, %zu char tokens",
         charmap_path.c_str(), sess.charmap.size(), total_pairs);
}

bool ensure_context_prefilled(NativeLmSession &sess, const std::string &ctx_utf8) {
    if (sess.ctx_tail >= 0 && sess.cached_ctx_utf8 == ctx_utf8) {
        return true;
    }

    auto history = utf8_to_u32(ctx_utf8);
    auto ctx_ids = nova_lm::context_helpers::context_tokens(*sess.tokenizer, history, 20, 28, false);

    std::vector<int> full_ctx;
    full_ctx.reserve(ctx_ids.size() + 1);
    full_ctx.push_back(sess.root_id);
    full_ctx.insert(full_ctx.end(), ctx_ids.begin(), ctx_ids.end());

    sess.beam_steps.clear();

    if (sess.lm.is_hybrid()) {
        if (!sess.lm.set_hybrid_context(full_ctx)) return false;
        sess.cached_ctx_utf8 = ctx_utf8;
        sess.cached_ctx_tokens = std::move(full_ctx);
        sess.ctx_tail = 0;
        return true;
    }

    sess.lm.truncate(0);
    int tail = -1;
    for (int tok : full_ctx) {
        tail = sess.lm.add(tail, tok);
        if (tail < 0) return false;
    }
    sess.lm.flush(true);

    sess.cached_ctx_utf8 = ctx_utf8;
    sess.cached_ctx_tokens = std::move(full_ctx);
    sess.ctx_tail = tail;
    return true;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeLoad(
    JNIEnv *env,
    jobject /*thiz*/,
    jstring jModelPath,
    jstring jCharmapPath,
    jint threads,
    jint cap) {
    std::string path = jstring_to_utf8(env, jModelPath);
    std::string charmap_path = jstring_to_utf8(env, jCharmapPath);
    if (path.empty()) return 0;

    try {
        auto sess = std::make_unique<NativeLmSession>();
        sess->tokenizer = std::make_unique<nova_lm::MixedTokenizer>(path);
        const int safe_threads = std::max(1, std::min(static_cast<int>(threads), 4));
        const int safe_cap = std::max(256, std::min(static_cast<int>(cap), 1536));

        if (!sess->lm.load(path, safe_threads, safe_cap, "", false, false, true, false)) {
            LOGE("TreeLM::load failed for %s", path.c_str());
            return 0;
        }

        sess->root_id = sess->tokenizer->root_token_id();
        if (sess->root_id < 0) {
            sess->root_id = nova_lm::context_helpers::root_token(*sess->tokenizer, true);
        }

        load_charmap_file(*sess, charmap_path);

        LOGI("Loaded Nova GGUF model: %s (layers=%d, d=%d, vocab=%d, hybrid=%d, repacked=%d, cap=%d)",
             path.c_str(), sess->lm.n_layer(), sess->lm.d_model(), sess->lm.vocab_size(),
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

/**
 * Desktop-identical GPT-2 character-level incremental prefix-tree beam search!
 *
 * Given canonical 2-letter ZRM syllable codes `zrmCodes[0..M-1]` and optional `lockedChars[0..M-1]`
 * (empty string = unlocked), runs GPT-2 beam search directly over `charmap.tsv` characters while
 * reusing the KV-cache prefix tree across keystrokes.
 *
 * Returns an array of strings encoded as `"<utf8_sentence>\t<float_log_score>"`, ordered best-first!
 */
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_novaime_android_engine_NativeNeuralLm_nativeBeamDecode(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong handle,
    jstring jContextBefore,
    jobjectArray jZrmCodes,
    jobjectArray jLockedChars,
    jint beamWidth) {
    if (handle == 0 || !jZrmCodes) return nullptr;
    const jsize m = env->GetArrayLength(jZrmCodes);
    if (m <= 0) return nullptr;

    auto *sess = reinterpret_cast<NativeLmSession *>(handle);
    // 仅字符词表模型（Nova-1 内置 / Nova-1 Lite GPT-2）走逐音节字符级前缀树 Beam Search；
    // 通用 BPE / 混合架构模型（Nova-1 Large / Ultra Qwen3）自动走 nativeScoreCandidates 整句打分重排。
    if (sess->lm.is_hybrid() || sess->tokenizer->is_general_bpe() || sess->charmap.empty()) {
        return nullptr;
    }

    std::string ctx_utf8 = jstring_to_utf8(env, jContextBefore);
    std::vector<std::string> codes(static_cast<size_t>(m));
    std::vector<std::string> locked(static_cast<size_t>(m));
    for (jsize i = 0; i < m; ++i) {
        auto jc = static_cast<jstring>(env->GetObjectArrayElement(jZrmCodes, i));
        codes[i] = jstring_to_utf8(env, jc);
        if (jc) env->DeleteLocalRef(jc);

        if (jLockedChars && i < env->GetArrayLength(jLockedChars)) {
            auto jl = static_cast<jstring>(env->GetObjectArrayElement(jLockedChars, i));
            locked[i] = jstring_to_utf8(env, jl);
            if (jl) env->DeleteLocalRef(jl);
        }
    }

    const int B = std::max(4, std::min(static_cast<int>(beamWidth), 16));
    std::vector<std::string> formatted_results;

    try {
        std::lock_guard<std::mutex> lock(sess->mu);
        if (!ensure_context_prefilled(*sess, ctx_utf8)) {
            return nullptr;
        }

        // 1. Find longest reusable prefix in cached beam steps (incremental KV-cache reuse!)
        size_t match = 0;
        while (match < sess->beam_steps.size() && match < codes.size()) {
            if (sess->beam_steps[match].code == codes[match] &&
                sess->beam_steps[match].locked_char == locked[match]) {
                ++match;
            } else {
                break;
            }
        }

        // If tree is near capacity, restart cleanly from context root
        const int needed_estimate = static_cast<int>((codes.size() - match) * B);
        const int keep_tree_size = match == 0
            ? static_cast<int>(sess->cached_ctx_tokens.size())
            : sess->beam_steps[match - 1].tree_size_after;

        if (keep_tree_size + needed_estimate + 16 >= sess->lm.max_pos() ||
            keep_tree_size + needed_estimate + 16 >= 1480) {
            match = 0;
            sess->beam_steps.clear();
            sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
        } else {
            sess->beam_steps.resize(match);
            sess->lm.truncate(keep_tree_size);
        }

        // Starting active beams
        std::vector<BeamHyp> active;
        if (match == 0) {
            active.push_back({sess->ctx_tail, 0.0f, ""});
        } else {
            active = sess->beam_steps.back().beams;
        }

        // 2. Step forward ONLY for the new syllables `match .. m-1`!
        for (size_t step = match; step < codes.size(); ++step) {
            const std::string &code = codes[step];
            const std::string &pin = locked[step];

            std::vector<std::pair<int, std::string>> allowed;
            if (!pin.empty()) {
                int tid = sess->tokenizer->token_id(pin);
                if (tid >= 0 && tid < sess->lm.vocab_size()) {
                    allowed.emplace_back(tid, pin);
                }
            }
            if (allowed.empty()) {
                auto it = sess->charmap.find(code);
                if (it != sess->charmap.end()) {
                    allowed = it->second;
                }
            }
            if (allowed.empty()) {
                // Unknown syllable code: abort neural beam so caller falls back cleanly
                sess->beam_steps.clear();
                sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));
                return nullptr;
            }

            struct Proposal {
                int parent_node;
                int tok_id;
                float score;
                std::string text;
            };
            std::vector<Proposal> proposals;
            proposals.reserve(active.size() * std::min<size_t>(allowed.size(), 16));

            for (const auto &hyp : active) {
                // Score all allowed characters for this syllable using fast dot-product logp()
                std::vector<std::pair<float, size_t>> local_top;
                local_top.reserve(allowed.size());
                for (size_t a = 0; a < allowed.size(); ++a) {
                    float lp = sess->lm.logp(hyp.node, allowed[a].first);
                    local_top.emplace_back(lp, a);
                }
                const size_t k_local = std::min<size_t>(local_top.size(), static_cast<size_t>(B));
                std::partial_sort(local_top.begin(), local_top.begin() + k_local, local_top.end(),
                                  [](const auto &x, const auto &y) { return x.first > y.first; });
                for (size_t k = 0; k < k_local; ++k) {
                    const auto &[lp, aidx] = local_top[k];
                    proposals.push_back({
                        hyp.node,
                        allowed[aidx].first,
                        hyp.score + lp,
                        hyp.text_utf8 + allowed[aidx].second
                    });
                }
            }

            if (proposals.empty()) return nullptr;

            // Sort globally and keep top-B distinct strings
            std::sort(proposals.begin(), proposals.end(),
                      [](const Proposal &a, const Proposal &b) { return a.score > b.score; });

            std::vector<BeamHyp> next_beams;
            next_beams.reserve(static_cast<size_t>(B));
            const bool is_last_step = (step + 1 == codes.size());

            for (const auto &p : proposals) {
                bool dup = false;
                for (const auto &nb : next_beams) {
                    if (nb.text_utf8 == p.text) {
                        dup = true;
                        break;
                    }
                }
                if (dup) continue;

                // Always add the node so the next keystroke can extend it without re-running!
                int child = sess->lm.add(p.parent_node, p.tok_id);
                if (child < 0) {
                    // Tree full: return best proposals scored so far without failing
                    next_beams.push_back({p.parent_node, p.score, p.text});
                } else {
                    next_beams.push_back({child, p.score, p.text});
                }
                if (static_cast<int>(next_beams.size()) >= B) break;
            }

            // Single batched flush on ONLY <= B new nodes!
            sess->lm.flush(false);

            active = std::move(next_beams);
            sess->beam_steps.push_back({code, pin, sess->lm.size(), active});
            (void)is_last_step;
        }

        formatted_results.reserve(active.size());
        for (const auto &h : active) {
            formatted_results.push_back(h.text_utf8 + "\t" + std::to_string(h.score));
        }
    } catch (const std::exception &e) {
        LOGE("Exception in nativeBeamDecode: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("Unknown exception in nativeBeamDecode");
        return nullptr;
    }

    jclass strClass = env->FindClass("java/lang/String");
    if (!strClass) return nullptr;
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(formatted_results.size()), strClass, nullptr);
    if (!out) return nullptr;
    for (size_t i = 0; i < formatted_results.size(); ++i) {
        jstring s = env->NewStringUTF(formatted_results[i].c_str());
        env->SetObjectArrayElement(out, static_cast<jsize>(i), s);
        if (s) env->DeleteLocalRef(s);
    }
    return out;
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
            sess->beam_steps.clear();
            sess->lm.truncate(static_cast<int>(sess->cached_ctx_tokens.size()));

            nova_lm::context_helpers::TokenPrefixes tp;
            std::vector<std::vector<int>> seqs;
            seqs.reserve(cands.size());
            size_t fit = 0;
            const int base_nodes = sess->lm.size();
            constexpr int kMaxNewNodesPerFlush = 144;

            for (const auto &c : cands) {
                auto ids = sess->tokenizer->encode(c);
                const size_t add_len = ids.size() > 1 ? ids.size() - 1 : 0;
                if (add_len > 0) {
                    if (sess->lm.size() - base_nodes + static_cast<int>(add_len) > kMaxNewNodesPerFlush && fit >= 2) {
                        break;
                    }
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
    if (!out) return nullptr;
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
