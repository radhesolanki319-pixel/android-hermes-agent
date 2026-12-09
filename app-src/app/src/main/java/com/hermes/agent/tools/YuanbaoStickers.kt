package com.hermes.agent.tools

import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Yuanbao sticker catalogue — PARITY_LIST §6a (Yuanbao tools, kul 5).
 *
 * Asal roop: `gateway/platforms/yuanbao_sticker.py` — builtin sticker
 * table (package 1003, 128x128 png, name == key) + fuzzy search
 * (chatbot-web `sticker-cache.ts.searchStickers` se mila hua) +
 * TIMFaceElem message body builders.
 *
 * Android roop ke niyam (pakka):
 * - **Table akshar-ba-akshar** — saare 59 stickers (name, sticker_id,
 *   description) asal `_STICKERS` se liye gaye hain; package_id hamesha
 *   "1003", width/height 128, formats "png".
 * - **Scoring asal jaisa** — `_score_field` ke saare 8 terms (exact
 *   100, substring 92+min(6,len), prefix 88, compact-substring 86,
 *   multiset 62, bigram 58, subsequence 52, single-char 68), name
 *   weight 1.0, description weight 0.88, sticker_id exact 100 /
 *   substring 84; floor rule (top>=22 → 18, top>=12 → max(10, top/2),
 *   warna max(6, top*0.35)); sort stable descending (Python sort
 *   jaisa); khaali query par table order.
 * - **NFKC + lowercase** — `java.text.Normalizer` (NFKC) + locale-free
 *   `lowercase()`; Python `unicodedata.normalize("NFKC")` + `.lower()`
 *   ke barabar (BMP text par).
 * - **Random** — `getRandomSticker` asal `random.choice` jaisa hai;
 *   oracle sirf set-membership jaanchta hai, exact value nahi.
 * - **`buildStickerMsgBody`** ka JSON `json.dumps(..., ensure_ascii=False,
 *   separators=(",", ":"))` jaisa hai — key order sticker_id,
 *   package_id, width, height, formats, name; CJK bina escape ke.
 */

data class YuanbaoSticker(
    val name: String,
    val stickerId: String,
    val description: String,
    val packageId: String = "1003",
    val width: Int = 128,
    val height: Int = 128,
    val formats: String = "png"
)

/** Asal `_STICKERS` — (name, sticker_id, description), table order me. */
val YUANBAO_STICKER_CATALOG: List<YuanbaoSticker> = listOf(
    YuanbaoSticker("六六六", "278", "666 厉害 牛 棒 绝了 好强 awesome"),
    YuanbaoSticker("我想开了", "262", "想开 佛系 释怀 顿悟 看淡了 无所谓"),
    YuanbaoSticker("害羞", "130", "腼腆 不好意思 脸红 娇羞 羞涩 捂脸"),
    YuanbaoSticker("比心", "252", "笔芯 爱你 爱心手势 love heart 喜欢你"),
    YuanbaoSticker("委屈", "125", "难过 想哭 可怜巴巴 瘪嘴 受伤 被欺负"),
    YuanbaoSticker("亲亲", "146", "么么 mua 亲一下 kiss 飞吻 啵"),
    YuanbaoSticker("酷", "131", "帅 墨镜 cool 高冷 有型 swagger"),
    YuanbaoSticker("睡", "145", "睡觉 困 zzZ 打盹 躺平 休眠 sleepy"),
    YuanbaoSticker("发呆", "152", "懵 愣住 放空 呆滞 出神 脑子空白"),
    YuanbaoSticker("可怜", "157", "卖萌 求饶 委屈巴巴 弱小 拜托 眼巴巴"),
    YuanbaoSticker("摊手", "200", "无奈 没办法 耸肩 随便 那咋整 whatever"),
    YuanbaoSticker("头大", "213", "头疼 烦恼 郁闷 难搞 崩溃 一团乱"),
    YuanbaoSticker("吓", "256", "害怕 惊恐 震惊 吓一跳 恐怖 怂"),
    YuanbaoSticker("吐血", "203", "无语 崩溃 被雷 内伤 一口老血 屮"),
    YuanbaoSticker("哼", "185", "傲娇 生气 不满 撇嘴 不理 赌气"),
    YuanbaoSticker("嘿嘿", "220", "坏笑 猥琐笑 偷笑 憨笑 得意 你懂的"),
    YuanbaoSticker("头秃", "218", "程序员 加班 焦虑 没头发 秃了 肝爆"),
    YuanbaoSticker("暗中观察", "221", "窥屏 潜水 偷偷看 角落 围观 屏住呼吸"),
    YuanbaoSticker("我酸了", "224", "嫉妒 柠檬精 羡慕 吃柠檬 眼红 恰柠檬"),
    YuanbaoSticker("打call", "246", "应援 加油 支持 喝彩 助威 call"),
    YuanbaoSticker("庆祝", "251", "祝贺 开心 耶 party 胜利 干杯"),
    YuanbaoSticker("奋斗", "151", "努力 加油 拼搏 冲 干劲 卷起来"),
    YuanbaoSticker("惊讶", "143", "震惊 哇 不敢相信 OMG 居然 这么离谱"),
    YuanbaoSticker("疑问", "144", "问号 不懂 啥 为什么 啥情况 懵逼问"),
    YuanbaoSticker("仔细分析", "248", "思考 推敲 认真 研究 琢磨 让我想想"),
    YuanbaoSticker("撅嘴", "184", "嘟嘴 卖萌 不高兴 撒娇 嘴翘"),
    YuanbaoSticker("泪奔", "199", "大哭 伤心 破防 感动哭 泪流满面 呜呜"),
    YuanbaoSticker("尊嘟假嘟", "276", "真的假的 真假 可爱问 你骗我 是不是"),
    YuanbaoSticker("略略略", "113", "调皮 吐舌 不服 略 气死你 鬼脸"),
    YuanbaoSticker("困", "180", "想睡 倦 打哈欠 睁不开眼 好困啊 sleepy"),
    YuanbaoSticker("折磨", "181", "难受 痛苦 煎熬 蚌埠住了 受不了 要命"),
    YuanbaoSticker("抠鼻", "182", "不屑 无聊 淡定 无所谓 鄙视 挖鼻"),
    YuanbaoSticker("鼓掌", "183", "拍手 叫好 赞同 666 喝彩 掌声"),
    YuanbaoSticker("斜眼笑", "204", "滑稽 坏笑 doge 意味深长 阴阳怪气 嘿嘿嘿"),
    YuanbaoSticker("辣眼睛", "216", "看不下去 cringe 毁三观 太丑了 瞎了"),
    YuanbaoSticker("哦哟", "217", "惊讶 起哄 哇哦 有戏 不简单 哟"),
    YuanbaoSticker("吃瓜", "222", "围观 看戏 八卦 路人 看热闹 板凳"),
    YuanbaoSticker("狗头", "225", "doge 保命 开玩笑 滑稽 反讽 懂的都懂"),
    YuanbaoSticker("敬礼", "227", "salute 尊重 收到 遵命 致敬 报告"),
    YuanbaoSticker("哦", "231", "知道了 明白 敷衍 嗯 这样啊 收到"),
    YuanbaoSticker("拿到红包", "236", "红包 谢谢老板 发财 开心 抢到了 欧气"),
    YuanbaoSticker("牛吖", "239", "牛 厉害 强 666 佩服 大佬"),
    YuanbaoSticker("贴贴", "272", "抱抱 亲昵 蹭蹭 亲密 靠靠 撒娇贴"),
    YuanbaoSticker("爱心", "138", "心 love 喜欢你 红心 示爱 么么哒"),
    YuanbaoSticker("晚安", "170", "好梦 睡了 night 早点休息 安啦 moon"),
    YuanbaoSticker("太阳", "176", "晴天 早上好 阳光 morning 好天气 日"),
    YuanbaoSticker("柠檬", "266", "酸 嫉妒 柠檬精 羡慕 我酸 恰柠檬"),
    YuanbaoSticker("大冤种", "267", "倒霉 吃亏 自嘲 好心没好报 背锅 工具人"),
    YuanbaoSticker("吐了", "132", "恶心 yue 受不了 嫌弃 想吐 生理不适"),
    YuanbaoSticker("怒", "134", "生气 愤怒 火大 暴躁 气炸 怼"),
    YuanbaoSticker("玫瑰", "165", "花 示爱 表白 浪漫 送你花 情人节"),
    YuanbaoSticker("凋谢", "119", "花谢 失恋 难过 枯萎 心碎 凉了"),
    YuanbaoSticker("点赞", "159", "赞 认同 好棒 good like 大拇指 顶"),
    YuanbaoSticker("握手", "164", "合作 你好 商务 hello deal 成交 友好"),
    YuanbaoSticker("抱拳", "163", "谢谢 失敬 江湖 承让 拜托 有礼"),
    YuanbaoSticker("ok", "169", "好的 收到 没问题 okay 行 可以 懂了"),
    YuanbaoSticker("拳头", "174", "加油 干 冲 fight 力量 击拳 硬气"),
    YuanbaoSticker("鞭炮", "191", "过年 喜庆 爆竹 春节 噼里啪啦 红"),
    YuanbaoSticker("烟花", "258", "庆典 漂亮 新年 嘭 绽放 节日快乐")
)

/** Asal `STICKER_MAP` — name → sticker dict (table order barkaraar). */
val YUANBAO_STICKER_MAP: Map<String, YuanbaoSticker> =
    YUANBAO_STICKER_CATALOG.associateBy { it.name }

/** Asal `get_sticker_by_id` — khaali id par null. */
fun getYuanbaoStickerById(stickerId: String?): YuanbaoSticker? {
    if (stickerId.isNullOrEmpty()) return null
    val sid = stickerId.trim()
    return YUANBAO_STICKER_MAP.values.firstOrNull { it.stickerId == sid }
}

/** Asal `get_sticker_by_name` — exact → substring (dono taraf) → description → best search hit. */
fun getYuanbaoStickerByName(name: String?): YuanbaoSticker? {
    if (name.isNullOrEmpty()) return null
    val query = name.trim()
    YUANBAO_STICKER_MAP[query]?.let { return it }
    for ((key, sticker) in YUANBAO_STICKER_MAP) {
        if (query in key || key in query) return sticker
    }
    for (sticker in YUANBAO_STICKER_MAP.values) {
        if (query in sticker.description) return sticker
    }
    val matches = searchYuanbaoStickers(query, limit = 1)
    return matches.firstOrNull()
}

/** Asal `get_random_sticker` — category ho toh usse milte stickers me se, warna sab me se. */
fun getRandomYuanbaoSticker(category: String? = null, random: Random = Random.Default): YuanbaoSticker {
    val candidates = if (category != null) {
        YUANBAO_STICKER_MAP.values.filter { category in it.description || category in it.name }
    } else {
        emptyList()
    }
    val pool = if (candidates.isNotEmpty()) candidates else YUANBAO_STICKER_MAP.values.toList()
    return pool[random.nextInt(pool.size)]
}

// --- Fuzzy search (asal `yuanbao_sticker.py` ke scoring helpers) ---

/** Python `str.strip()` jaisa — Unicode whitespace (NBSP samet) hatata hai. */
internal fun pythonStrip(raw: String): String {
    var start = 0
    var end = raw.length
    while (start < end && raw[start].isPythonSpace()) start++
    while (end > start && raw[end - 1].isPythonSpace()) end--
    return raw.substring(start, end)
}

internal fun Char.isPythonSpace(): Boolean =
    Character.isWhitespace(this) || this == '\u00A0' || this == '\u1680' ||
        this in '\u2000'..'\u200A' || this == '\u2028' || this == '\u2029' ||
        this == '\u202F' || this == '\u205F' || this == '\u3000'

internal fun yuanbaoNormalizeText(raw: String?): String =
    Normalizer.normalize(raw ?: "", Normalizer.Form.NFKC).let { pythonStrip(it) }.lowercase()

private val YUANBAO_PUNCT_RE = Regex("[\\s\u3000\\-_·.,，。!！?？\"“”'‘’、/\\\\]+")

internal fun yuanbaoCompactText(raw: String?): String =
    YUANBAO_PUNCT_RE.replace(yuanbaoNormalizeText(raw), "")

internal fun yuanbaoMultisetCharHitRatio(needle: String, haystack: String): Double {
    if (needle.isEmpty()) return 0.0
    val needleCounts = needle.groupingBy { it }.eachCount()
    val hayCounts = haystack.groupingBy { it }.eachCount()
    var hit = 0
    for ((ch, count) in needleCounts) hit += min(count, hayCounts[ch] ?: 0)
    return hit.toDouble() / needle.length
}

internal fun yuanbaoBigramJaccard(a: String, b: String): Double {
    if (a.length < 2 || b.length < 2) return 0.0
    val setA = (0 until a.length - 1).map { a.substring(it, it + 2) }.toSet()
    val setB = (0 until b.length - 1).map { b.substring(it, it + 2) }.toSet()
    return (setA intersect setB).size.toDouble() / (setA union setB).size
}

internal fun yuanbaoLongestSubsequenceRatio(needle: String, haystack: String): Double {
    if (needle.isEmpty()) return 0.0
    var j = 0
    for (ch in haystack) {
        if (j >= needle.length) break
        if (ch == needle[j]) j++
    }
    return j.toDouble() / needle.length
}

internal fun yuanbaoScoreField(haystack: String, query: String): Double {
    val hay = yuanbaoNormalizeText(haystack)
    val q = yuanbaoNormalizeText(query)
    if (hay.isEmpty() || q.isEmpty()) return 0.0
    val hayC = yuanbaoCompactText(haystack)
    val qC = yuanbaoCompactText(query)
    var best = 0.0
    if (hay == q) best = max(best, 100.0)
    if (q in hay) best = max(best, 92.0 + min(6, q.length))
    if (q.length >= 2 && hay.startsWith(q)) best = max(best, 88.0)
    if (qC.isNotEmpty() && qC in hayC) best = max(best, 86.0)
    best = max(best, yuanbaoMultisetCharHitRatio(qC, hayC) * 62)
    best = max(best, yuanbaoBigramJaccard(qC, hayC) * 58)
    best = max(best, yuanbaoLongestSubsequenceRatio(qC, hayC) * 52)
    if (q.length == 1 && q in hay) best = max(best, 68.0)
    return best
}

/** Asal `search_stickers` — limit clamp 1..500; khaali query par table order. */
fun searchYuanbaoStickers(query: String?, limit: Int = 10): List<YuanbaoSticker> {
    val safeLimit = max(1, min(500, limit.takeIf { it != 0 } ?: 10))
    val qNorm = yuanbaoNormalizeText(query)
    if (query.isNullOrEmpty() || qNorm.isEmpty()) {
        return YUANBAO_STICKER_MAP.values.take(safeLimit)
    }
    val scored = YUANBAO_STICKER_MAP.values.map { sticker ->
        val sidNorm = yuanbaoNormalizeText(sticker.stickerId.trim())
        val idScore = when {
            sidNorm == qNorm -> 100.0
            sidNorm.isNotEmpty() && qNorm in sidNorm -> 84.0
            else -> 0.0
        }
        val score = maxOf(
            yuanbaoScoreField(sticker.name, query),
            yuanbaoScoreField(sticker.description, query) * 0.88,
            idScore
        )
        score to sticker
    }
    // Python `sort(reverse=True)` stable hai — Kotlin `sortedByDescending` bhi stable hai.
    val sorted = scored.sortedByDescending { it.first }
    val top = sorted.firstOrNull()?.first ?: 0.0
    if (top <= 0) return sorted.take(safeLimit).map { it.second }
    val floor = when {
        top >= 22 -> 18.0
        top >= 12 -> max(10.0, top * 0.5)
        else -> max(6.0, top * 0.35)
    }
    val filtered = sorted.filter { it.first >= floor }
    return (if (filtered.isNotEmpty()) filtered else sorted).take(safeLimit).map { it.second }
}

// --- TIMFaceElem message body builders ---

/** Chhota JSON string escape — `json.dumps(..., ensure_ascii=False)` jaisa (CJK bina escape). */
internal fun yuanbaoJsonEscape(raw: String): String {
    val out = StringBuilder()
    for (ch in raw) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            '\b' -> out.append("\\b")
            '' -> out.append("\\f")
            else -> {
                if (ch.code < 0x20) out.append("\\u%04x".format(ch.code)) else out.append(ch)
            }
        }
    }
    return out.toString()
}

/**
 * Asal `build_face_msg_body` — JSON string me ek TIMFaceElem wala array.
 * `face_index > 0` purana QQ emoji ID hota hai; Yuanbao convention me index hamesha 0.
 */
fun buildYuanbaoFaceMsgBody(faceIndex: Int, faceType: Int = 1, data: String? = null): String {
    val content = buildString {
        append("{\"index\":").append(faceIndex)
        if (data != null) append(",\"data\":\"").append(yuanbaoJsonEscape(data)).append("\"")
        append("}")
    }
    return "[{\"msg_type\":\"TIMFaceElem\",\"msg_content\":$content}]"
}

/** Asal `build_sticker_msg_body` — sticker dict se TIMFaceElem body (data = sticker metadata JSON). */
fun buildYuanbaoStickerMsgBody(sticker: YuanbaoSticker): String {
    val dataPayload = buildString {
        append("{\"sticker_id\":\"").append(yuanbaoJsonEscape(sticker.stickerId)).append("\"")
        append(",\"package_id\":\"").append(yuanbaoJsonEscape(sticker.packageId)).append("\"")
        append(",\"width\":").append(sticker.width)
        append(",\"height\":").append(sticker.height)
        append(",\"formats\":\"").append(yuanbaoJsonEscape(sticker.formats)).append("\"")
        append(",\"name\":\"").append(yuanbaoJsonEscape(sticker.name)).append("\"}")
    }
    return buildYuanbaoFaceMsgBody(faceIndex = 0, data = dataPayload)
}
