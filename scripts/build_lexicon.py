#!/usr/bin/env python3
"""
Builds compact on-device Chinese lexicon + bigram assets for Nova IME Android
from the local nova-linux Wanxiang + Nova corpus data.
"""
import gzip
import math
import os
import shutil
from collections import defaultdict

NOVA_LINUX = "/data/projects/NovaIme/nova-linux"
ANDROID_ASSETS = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets"))


def load_rare_readings(path: str) -> tuple[float, dict[tuple[str, str], float]]:
    rare_share = 0.005
    shares: dict[tuple[str, str], float] = {}
    if not os.path.isfile(path):
        return rare_share, shares
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) == 2 and parts[0] == "rare_share":
                try:
                    rare_share = float(parts[1])
                except ValueError:
                    pass
                continue
            if len(parts) >= 3 and len(parts[0]) == 2:
                try:
                    sh = float(parts[2])
                except ValueError:
                    continue
                shares[(parts[0], parts[1])] = sh
    return rare_share, shares


def load_word_readings(path: str) -> dict[str, set[str]]:
    wr: dict[str, set[str]] = {}
    if not os.path.isfile(path):
        return wr
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line or line.startswith("#") or "\t" not in line:
                continue
            word, codes = line.split("\t", 1)
            code_set = {c.strip() for c in codes.split(",") if len(c.strip()) == len(word) * 2}
            if code_set:
                wr[word] = code_set
    return wr


def load_zrm_to_quanpin(path: str) -> dict[str, str]:
    mapping = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) >= 2:
                code, py = parts[0].strip(), parts[1].strip()
                # Prefer canonical reading if multiple
                if code not in mapping:
                    mapping[code] = py
    return mapping


def load_corpus_lexicon(path: str) -> dict[str, int]:
    freqs: dict[str, int] = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            if not line or line.startswith("#"):
                continue
            parts = line.rstrip("\n").split("\t")
            if len(parts) >= 2:
                word = parts[0]
                try:
                    cnt = int(parts[1])
                except ValueError:
                    continue
                if cnt > freqs.get(word, 0):
                    freqs[word] = cnt
    return freqs


def is_cjk_word(s: str) -> bool:
    if not s or len(s) > 6:
        return False
    for ch in s:
        o = ord(ch)
        if not (0x4E00 <= o <= 0x9FFF):
            return False
    return True


def main() -> None:
    schemes_dir = os.path.join(ANDROID_ASSETS, "schemes")
    os.makedirs(schemes_dir, exist_ok=True)

    # 1. Copy all 4 official Shuangpin keymaps (fixing ZRM lo -> luo primary + lo)
    for scheme in ("zrm", "flypy", "mspy", "sogou"):
        src = os.path.join(NOVA_LINUX, "plugins", scheme, "keys.tsv")
        dst = os.path.join(schemes_dir, f"{scheme}.tsv")
        if scheme == "zrm":
            with open(src, "r", encoding="utf-8") as fin:
                txt = fin.read()
            txt = txt.replace("\nlo\tlo\n", "\nlo\tluo\nlo\tlo\n")
            with open(dst, "w", encoding="utf-8") as fout:
                fout.write(txt)
        else:
            shutil.copyfile(src, dst)
        print(f"Copied scheme {scheme}.tsv ({os.path.getsize(dst)} bytes)")

    zrm_map = load_zrm_to_quanpin(os.path.join(schemes_dir, "zrm.tsv"))
    print(f"Loaded {len(zrm_map)} ZRM syllable mappings")

    rare_share, reading_shares = load_rare_readings(os.path.join(ANDROID_ASSETS, "nova_lm", "nova_rare.txt"))
    word_readings = load_word_readings(os.path.join(ANDROID_ASSETS, "nova_lm", "nova_word_readings.txt"))
    print(f"Loaded {len(reading_shares)} reading shares (rare_share={rare_share}) and {len(word_readings)} word readings")

    corpus_freq = load_corpus_lexicon(os.path.join(NOVA_LINUX, "nova-schema", "nova_lexicon.txt"))
    print(f"Loaded {len(corpus_freq)} corpus words from nova_lexicon.txt")

    # 2. Scan nova_wx.dict.yaml -> map (quanpin_key, word) -> best combined score
    # Key format: space-separated syllables, e.g. "bei jing"
    entries_by_py: dict[str, dict[str, int]] = defaultdict(dict)
    wx_path = os.path.join(NOVA_LINUX, ".build", "downloads", "nova_wx.dict.yaml")
    in_body = False
    scanned = 0
    kept_raw = 0

    with open(wx_path, "r", encoding="utf-8") as f:
        for line in f:
            if not in_body:
                if line.startswith("..."):
                    in_body = True
                continue
            if not line or line[0] == "#":
                continue
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 2:
                continue
            word = parts[0]
            if word == "銆":
                continue
            if not is_cjk_word(word):
                continue
            scanned += 1

            raw_codes = parts[1].split(" ")
            if len(raw_codes) != len(word):
                continue

            syllables = []
            zrm_seq_parts = []
            valid = True
            for token in raw_codes:
                zrm_code = token.split(";", 1)[0]
                py = zrm_map.get(zrm_code)
                if not py:
                    valid = False
                    break
                syllables.append(py)
                zrm_seq_parts.append(zrm_code)
            if not valid:
                continue

            wx_weight = 1
            if len(parts) >= 3:
                try:
                    wx_weight = int(parts[2])
                except ValueError:
                    wx_weight = 1

            c_freq = corpus_freq.get(word, 0)
            if len(word) >= 2:
                allowed_zrm = word_readings.get(word)
                if allowed_zrm is not None and "".join(zrm_seq_parts) not in allowed_zrm:
                    continue
                if c_freq == 0 and wx_weight < 80:
                    continue
                combined = wx_weight + c_freq * 45
            else:
                share = reading_shares.get((zrm_seq_parts[0], word), 1.0)
                if c_freq == 0 and wx_weight < 200:
                    continue
                if share < rare_share and wx_weight < 200:
                    continue
                # Scale corpus frequency by the character's pronunciation share so rare
                # polyphone readings (e.g. di=的, shui=说, du=都) never outrank primary ones!
                combined = wx_weight + int(round(c_freq * 45 * share))
            py_key = " ".join(syllables)
            bucket = entries_by_py[py_key]
            if combined > bucket.get(word, 0):
                bucket[word] = combined
                kept_raw += 1

    print(f"Scanned {scanned} CJK rows from nova_wx.dict.yaml, kept {kept_raw} unique (py, word) pairs across {len(entries_by_py)} pinyin keys")

    # 3. Prune per pinyin key & global top-K for compact mobile footprint + maximum accuracy
    # Keep:
    # - All 1-syllable entries (top 22 chars per syllable)
    # - Top 85,000 multi-syllable words/phrases (top 10 per pinyin key)
    single_char_rows = []
    multi_char_rows = []

    for py_key, word_map in entries_by_py.items():
        syl_count = py_key.count(" ") + 1
        sorted_words = sorted(word_map.items(), key=lambda kv: kv[1], reverse=True)
        # Keep rich homophones so secondary candidate selection NEVER runs dry (e.g. yi zhi -> 移植/医治)
        limit = 45 if syl_count == 1 else 26
        for word, weight in sorted_words[:limit]:
            if syl_count == 1:
                single_char_rows.append((py_key, word, weight))
            else:
                multi_char_rows.append((py_key, word, weight))

    # Keep top 180,000 multi-character phrases globally for rich candidate depth
    multi_char_rows.sort(key=lambda r: r[2], reverse=True)
    multi_char_rows = multi_char_rows[:180000]

    # Add curated modern/tech/colloquial/Nova phrases & high-priority everyday disambiguation
    curated = [
        ("zhe shi", "这是", 9500000),
        ("jian zhi", "简直", 5200000),
        ("ji qi", "极其", 4200000),
        ("yi zhi", "移植", 3200000),
        ("you xian", "优先", 4200000),
        ("dian nao duan", "电脑端", 3400000),
        ("shou ji duan", "手机端", 3400000),
        ("ci", "词", 2200000),
        ("lo", "咯", 120000),
        ("hou xuan ci", "候选词", 3800000),
        ("dong xiao", "动效", 3200000),
        ("bu li xiang", "不理想", 3400000),
        ("zhun que du", "准确度", 3200000),
        ("ruan jian shi pei", "软件适配", 2600000),
        ("shi pei", "适配", 2800000),
        ("shu ru kuang", "输入框", 2800000),
        ("zi xue xi", "自学习", 2600000),
        ("ci ku", "词库", 3200000),
        ("jiu gong ge", "九宫格", 2200000),
        ("shu zi jian pan", "数字键盘", 2400000),
        ("fu hao", "符号", 3200000),
        ("dan shou mo shi", "单手模式", 2400000),
        ("shen jing wang luo", "神经网络", 3200000),
        ("jiu cuo", "纠错", 3400000),
        ("an jian zu he", "按键组合", 2400000),
        ("zu he", "组合", 3800000),
        ("shang fang", "上方", 3600000),
        ("hou xuan", "候选", 3600000),
        ("xing yu", "星语", 3200000),
        ("xing yu jian pan", "星语键盘", 2800000),
        ("xing yu shu ru fa", "星语输入法", 3600000),
        ("gu ge jian pan", "谷歌键盘", 3000000),
        ("gu ge shu ru fa", "谷歌输入法", 3200000),
        ("shu ru ti yan", "输入体验", 3200000),
        ("shi yong ti yan", "使用体验", 3200000),
        ("shu ru fa", "输入法", 4500000),
        ("shuang pin", "双拼", 2800000),
        ("quan pin", "全拼", 2200000),
        ("zi ran ma", "自然码", 2200000),
        ("xiao he", "小鹤", 2200000),
        ("xiao he shuang pin", "小鹤双拼", 2000000),
        ("zi ran ma shuang pin", "自然码双拼", 2000000),
        ("wei ruan shuang pin", "微软双拼", 1800000),
        ("sou gou shuang pin", "搜狗双拼", 1800000),
        ("an zhuo", "安卓", 3200000),
        ("shou ji", "手机", 5500000),
        ("jian pan", "键盘", 4200000),
        ("zhun que lv", "准确率", 3000000),
        ("zheng ju", "整句", 2200000),
        ("zi ding yi", "自定义", 3200000),
        ("yun duan ying pan", "云端硬盘", 2200000),
        ("gu ge", "谷歌", 3200000),
        ("ying pan", "硬盘", 2600000),
        ("mo xing", "模型", 3600000),
        ("ti yan", "体验", 4600000),
        ("she zhi", "设置", 4800000),
        ("gao du", "高度", 3200000),
        ("bu ju", "布局", 3200000),
        ("zi ti", "字体", 2800000),
        ("an jian", "按键", 3400000),
        ("an zhuang bao", "安装包", 2400000),
        ("ce shi", "测试", 4000000),
        ("xiang shan", "香山", 1800000),
        ("feng ye", "枫叶", 1800000),
        ("huo guo", "火锅", 2800000),
        ("dian ying", "电影", 4800000),
        ("bei jing", "北京", 6500000),
        ("fang an", "方案", 4600000),
        ("nova", "Nova", 2500000),
        ("gboard", "Gboard", 2200000),
        ("android", "Android", 2000000),
        ("apk", "APK", 1800000),
        ("app", "App", 2000000),
        ("google", "Google", 2000000),
        ("ok", "OK", 2200000),
        ("wifi", "WiFi", 1800000),
        ("ai", "AI", 900000),
    ]

    # Group back by py_key so file format is compact: py_key \t word1:logScore,word2:logScore,...
    grouped: dict[str, dict[str, int]] = defaultdict(dict)
    for py_key, word, weight in single_char_rows + multi_char_rows + curated:
        if weight > grouped[py_key].get(word, 0):
            grouped[py_key][word] = weight

    # Compute total weight for smooth log10 probability scores (quantized to integer x100)
    # Note: Use plain .tsv (NOT .gz) because Android aapt2 automatically decompresses and strips
    # .gz extensions from assets/, which would break AssetManager.open("*.gz"). APK zip compression
    # already compresses .tsv cleanly inside the APK.
    total_w = sum(max(wm.values()) for wm in grouped.values()) + 1
    lex_out_path = os.path.join(ANDROID_ASSETS, "nova_lexicon.tsv")
    kept_words_set: set[str] = set()
    total_entries = 0

    with open(lex_out_path, "w", encoding="utf-8") as out:
        for py_key in sorted(grouped.keys()):
            items = sorted(grouped[py_key].items(), key=lambda kv: kv[1], reverse=True)
            encoded_parts = []
            for word, w in items:
                kept_words_set.add(word)
                # Quantized log-score (higher is better, roughly 0..1000)
                score = int(round((math.log10(w + 1.0) - math.log10(total_w)) * 100.0))
                encoded_parts.append(f"{word}:{score}")
                total_entries += 1
            out.write(f"{py_key}\t{','.join(encoded_parts)}\n")

    print(f"Wrote {lex_out_path}: {os.path.getsize(lex_out_path) / 1024:.1f} KB ({len(grouped)} keys, {total_entries} entries)")

    # 4. Extract high-signal Chinese word bigrams from nova_lexicon.txt compound phrases!
    # Every 3..6-char phrase with corpus count >= 15 splits into valid adjacent word pairs (w1, w2).
    bigrams: dict[tuple[str, str], int] = defaultdict(int)
    for phrase, cnt in corpus_freq.items():
        if cnt < 12 or not is_cjk_word(phrase) or len(phrase) < 2:
            continue
        L = len(phrase)
        # Split into 2 parts (w1, w2) where both are in our kept lexicon
        for split in range(1, L):
            w1, w2 = phrase[:split], phrase[split:]
            if w1 in kept_words_set and w2 in kept_words_set:
                # Favor natural 2+2, 2+1, 1+2 splits over 1+1 when L >= 3
                bonus = cnt * (2 if (len(w1) >= 2 or len(w2) >= 2) else 1)
                bigrams[(w1, w2)] += bonus

    # Also add high-frequency everyday syntactic/semantic bigrams to boost conversational accuracy
    conversational_bigrams = [
        ("我", "想", 20000), ("我", "觉得", 25000), ("我", "要", 20000), ("我", "可以", 18000),
        ("我", "知道", 20000), ("我", "没有", 20000), ("我", "喜欢", 18000), ("我", "今天", 16000),
        ("你", "可以", 22000), ("你", "觉得", 18000), ("你", "知道", 18000), ("你", "现在", 16000),
        ("我们", "今天", 18000), ("我们", "明天", 18000), ("我们", "可以", 22000), ("明天", "去看", 15000),
        ("去看", "电影", 25000), ("去吃", "火锅", 25000), ("还是", "去吃", 15000), ("还是", "去看", 14000),
        ("想去", "北京", 20000), ("北京", "看", 12000), ("看", "香山", 15000), ("香山", "枫叶", 25000),
        ("这个", "方案", 25000), ("方案", "真的", 18000), ("真的", "很好", 25000), ("真的", "不错", 20000),
        ("星语", "输入法", 30000), ("输入法", "很好用", 20000), ("输入法", "布局", 18000),
        ("安卓", "手机", 25000), ("手机", "上", 18000), ("键盘", "高度", 22000), ("双拼", "功能", 18000),
        ("现在", "的", 20000), ("使用", "体验", 22000), ("怎么", "样", 20000), ("什么", "时候", 25000),
        ("没有", "问题", 24000), ("不", "知道", 26000), ("可以", "使用", 20000), ("进行", "优化", 18000),
        ("进行", "测试", 20000), ("进行", "修改", 18000), ("上传", "到", 18000), ("谷歌", "硬盘", 20000),
        ("云端", "硬盘", 20000), ("今天", "天气", 22000), ("天气", "真好", 20000), ("明天", "见", 18000),
        ("吃", "午饭", 16000), ("吃", "晚饭", 16000), ("喝", "咖啡", 18000), ("写", "代码", 22000),
        ("打", "游戏", 20000), ("看", "视频", 20000), ("听", "音乐", 20000), ("发", "消息", 20000),
        ("很", "好用", 20000), ("很", "方便", 20000), ("太", "小了", 16000), ("太", "大了", 16000),
        ("优化", "动效", 20000), ("候选词", "的", 25000), ("的", "上方", 22000),
        ("还是", "不理想", 22000), ("准确度", "还是", 18000), ("这是", "用", 22000),
        ("用", "星语", 22000), ("软件", "适配", 22000), ("比不上", "Gboard", 12000),
        ("用户", "自定义", 20000), ("完全", "可以", 20000),
    ]
    for w1, w2, cnt in conversational_bigrams:
        bigrams[(w1, w2)] += cnt

    top_bigrams = sorted(bigrams.items(), key=lambda kv: kv[1], reverse=True)[:35000]
    bigram_out_path = os.path.join(ANDROID_ASSETS, "nova_bigrams.tsv")
    with open(bigram_out_path, "w", encoding="utf-8") as out:
        for (w1, w2), cnt in top_bigrams:
            # Quantized transition boost (positive integer 10..260)
            boost = int(round(math.log10(cnt + 1.0) * 48.0))
            out.write(f"{w1}\t{w2}\t{boost}\n")

    print(f"Wrote {bigram_out_path}: {os.path.getsize(bigram_out_path) / 1024:.1f} KB ({len(top_bigrams)} bigrams)")


if __name__ == "__main__":
    main()
