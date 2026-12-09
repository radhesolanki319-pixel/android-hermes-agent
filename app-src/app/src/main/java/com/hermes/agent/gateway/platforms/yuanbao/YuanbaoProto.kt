package com.hermes.agent.gateway.platforms.yuanbao

import java.util.concurrent.atomic.AtomicInteger

// Yuanbao WebSocket protocol — asal `gateway/platforms/yuanbao_proto.py`
// ka poora port. Har WebSocket frame ek ConnMsg protobuf hai (haath se
// likha wire-format, google.protobuf par nirbhar nahi):
//   ConnMsg { Head head=1 (cmd_type, cmd, seq_no, msg_id, module, ...); bytes data=2 }
//   data = business payload (InboundMessagePush / SendC2CMessageReq / ...,
//   service `yuanbao_openclaw_proxy`).
//
// Login me koi QR/scan nahi — auth `app_id` + `app_secret` se sign-token
// (YuanbaoSign.kt) aur phir WS par AUTH_BIND hai.

/** ConnMsg.Head.cmd_type — asal `CMD_TYPE`. */
object YuanbaoCmdType {
    const val REQUEST = 0
    const val RESPONSE = 1
    const val PUSH = 2
    const val PUSH_ACK = 3
}

/** Conn commands — asal `CMD`. */
object YuanbaoCmd {
    const val AUTH_BIND = "auth-bind"
    const val PING = "ping"
    const val KICKOUT = "kickout"
    const val UPDATE_META = "update-meta"
}

/** Conn module — asal `MODULE`. */
object YuanbaoModule {
    const val CONN_ACCESS = "conn_access"
}

/** Business service package — asal `_BIZ_PKG` (TS client wala chhota naam). */
const val YUANBAO_BIZ_PKG = "yuanbao_openclaw_proxy"

/** OpenClaw instance id — asal `HERMES_INSTANCE_ID` (fixed value 17). */
const val YUANBAO_HERMES_INSTANCE_ID = 17

/** Reply-heartbeat values — asal `WS_HEARTBEAT_RUNNING/FINISH`. */
const val YUANBAO_HEARTBEAT_RUNNING = 1
const val YUANBAO_HEARTBEAT_FINISH = 2

/** Protobuf wire types. */
private const val WT_VARINT = 0
private const val WT_64BIT = 1
private const val WT_LEN = 2
private const val WT_32BIT = 5

/** Badhta hua sequence number — asal `next_seq_no()` (uint32, overflow par 0). */
object YuanbaoSeq {
    private val counter = AtomicInteger(0)
    fun next(): Int {
        while (true) {
            val cur = counter.get()
            val nxt = (cur + 1) and 0xFFFFFFFF.toInt()
            if (counter.compareAndSet(cur, nxt)) return cur
        }
    }
    /** Test ke liye reset (asal me counter kabhi reset nahi hota). */
    fun resetForTest() { counter.set(0) }
}

/** Ek protobuf field — (field number, wire type, value: Long ya ByteArray). */
data class YuanbaoProtoField(val number: Int, val wireType: Int, val value: Any)

/** Varint encode — asal `_encode_varint` (negative = 64-bit two's complement). */
fun yuanbaoEncodeVarint(value: Long): ByteArray {
    var v = value
    val out = mutableListOf<Byte>()
    while (true) {
        val bits = (v and 0x7F).toByte()
        v = v ushr 7
        if (v == 0L) {
            out.add(bits)
            return out.toByteArray()
        }
        out.add((bits.toInt() or 0x80).toByte())
    }
}

/** Varint decode — asal `_decode_varint`, (value, newPos) deta hai. */
fun yuanbaoDecodeVarint(data: ByteArray, pos: Int): Pair<Long, Int> {
    var result = 0L
    var shift = 0
    var p = pos
    while (p < data.size) {
        val b = data[p].toInt() and 0xFF
        p++
        result = result or ((b and 0x7F).toLong() shl shift)
        shift += 7
        if (b and 0x80 == 0) break
        require(shift < 64) { "varint too long" }
    }
    return result to p
}

private fun yuanbaoEncodeField(number: Int, wireType: Int, valueBytes: ByteArray): ByteArray =
    yuanbaoEncodeVarint(((number shl 3) or wireType).toLong()) + valueBytes

private fun yuanbaoEncodeLengthPrefixed(bytes: ByteArray): ByteArray =
    yuanbaoEncodeVarint(bytes.size.toLong()) + bytes

private fun yuanbaoEncodeStringValue(s: String): ByteArray =
    yuanbaoEncodeLengthPrefixed(s.toByteArray(Charsets.UTF_8))

/** String field — asal `_s`. */
fun yuanbaoFieldString(number: Int, s: String): ByteArray =
    yuanbaoEncodeField(number, WT_LEN, yuanbaoEncodeStringValue(s))

/** Varint field — asal `_v`. */
fun yuanbaoFieldVarint(number: Int, n: Long): ByteArray =
    yuanbaoEncodeField(number, WT_VARINT, yuanbaoEncodeVarint(n))

/** Nested-message field — asal `_m`. */
fun yuanbaoFieldMessage(number: Int, bytes: ByteArray): ByteArray =
    yuanbaoEncodeField(number, WT_LEN, yuanbaoEncodeLengthPrefixed(bytes))

/** Saare fields parse karo — asal `_parse_fields`. */
fun yuanbaoParseFields(data: ByteArray): List<YuanbaoProtoField> {
    val fields = mutableListOf<YuanbaoProtoField>()
    var pos = 0
    while (pos < data.size) {
        val (tag, afterTag) = yuanbaoDecodeVarint(data, pos)
        pos = afterTag
        val wireType = (tag and 0x07).toInt()
        val number = (tag shr 3).toInt()
        when (wireType) {
            WT_VARINT -> {
                val (v, np) = yuanbaoDecodeVarint(data, pos)
                pos = np
                fields.add(YuanbaoProtoField(number, wireType, v))
            }
            WT_LEN -> {
                val (len, np) = yuanbaoDecodeVarint(data, pos)
                pos = np
                val end = (pos + len.toInt()).coerceAtMost(data.size)
                fields.add(YuanbaoProtoField(number, wireType, data.copyOfRange(pos, end)))
                pos = end
            }
            WT_64BIT, WT_32BIT -> {
                val len = if (wireType == WT_64BIT) 8 else 4
                val end = (pos + len).coerceAtMost(data.size)
                fields.add(YuanbaoProtoField(number, wireType, data.copyOfRange(pos, end)))
                pos = end
            }
            else -> throw IllegalArgumentException("unknown wire type $wireType at pos ${pos - 1}")
        }
    }
    return fields
}

/** Fields ko map me badlo — asal `_fields_to_dict`. */
fun yuanbaoFieldsToMap(fields: List<YuanbaoProtoField>): Map<Int, List<YuanbaoProtoField>> {
    val out = LinkedHashMap<Int, MutableList<YuanbaoProtoField>>()
    for (f in fields) out.getOrPut(f.number) { mutableListOf() }.add(f)
    return out
}

fun yuanbaoParseDict(data: ByteArray): Map<Int, List<YuanbaoProtoField>> =
    yuanbaoFieldsToMap(yuanbaoParseFields(data))

private fun yuanbaoFirst(map: Map<Int, List<YuanbaoProtoField>>, number: Int, wireType: Int): YuanbaoProtoField? {
    val entries = map[number] ?: return null
    val first = entries.firstOrNull() ?: return null
    return if (first.wireType == wireType) first else null
}

/** Pehla string field — asal `_get_string`. */
fun yuanbaoGetString(map: Map<Int, List<YuanbaoProtoField>>, number: Int, default: String = ""): String {
    val v = yuanbaoFirst(map, number, WT_LEN)?.value
    return if (v is ByteArray) v.toString(Charsets.UTF_8) else default
}

/** Pehla varint field — asal `_get_varint`. */
fun yuanbaoGetVarint(map: Map<Int, List<YuanbaoProtoField>>, number: Int, default: Long = 0L): Long {
    val v = yuanbaoFirst(map, number, WT_VARINT)?.value
    return if (v is Long) v else default
}

/** Pehla bytes field — asal `_get_bytes`. */
fun yuanbaoGetBytes(map: Map<Int, List<YuanbaoProtoField>>, number: Int, default: ByteArray = byteArrayOf()): ByteArray {
    val v = yuanbaoFirst(map, number, WT_LEN)?.value
    return if (v is ByteArray) v else default
}

/** Repeated bytes field — asal `_get_repeated_bytes`. */
fun yuanbaoGetRepeatedBytes(map: Map<Int, List<YuanbaoProtoField>>, number: Int): List<ByteArray> =
    (map[number] ?: emptyList()).filter { it.wireType == WT_LEN }.map { (it.value as ByteArray).copyOf() }

/** Repeated nested messages, dict form me — asal `_parse_repeated`. */
fun yuanbaoParseRepeated(map: Map<Int, List<YuanbaoProtoField>>, number: Int): List<Map<Int, List<YuanbaoProtoField>>> =
    yuanbaoGetRepeatedBytes(map, number).map { yuanbaoParseDict(it) }

// ---- MsgContent / MsgBodyElement ------------------------------------------
// MsgContent: 1 text, 2 uuid, 3 image_format, 4 data, 5 desc, 6 ext, 7 sound,
//   8 image_info_array (repeated), 9 index, 10 url, 11 file_size, 12 file_name,
//   999 ext_map (map<string,string>).

/** Ek image_info entry — asal `_IMAGE_INFO_SPEC`. */
data class YuanbaoImageInfo(
    val type: Int = 0,
    val size: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val url: String = ""
)

/** MsgContent — asal `_MSG_CONTENT_SPEC` + image_info_array + ext_map. */
data class YuanbaoMsgContent(
    val text: String = "",
    val uuid: String = "",
    val imageFormat: Int = 0,
    val data: String = "",
    val desc: String = "",
    val ext: String = "",
    val sound: String = "",
    val imageInfoArray: List<YuanbaoImageInfo> = emptyList(),
    val index: Long = 0,
    val url: String = "",
    val fileSize: Long = 0,
    val fileName: String = "",
    /** ext_map — key `wexin_forward_msg_<id>_<userid>` par base64 ForwardMsgData hota hai. */
    val extMap: Map<String, String> = emptyMap()
)

/** MsgBodyElement — 1 msg_type, 2 msg_content. */
data class YuanbaoMsgBodyElement(
    val msgType: String,
    val msgContent: YuanbaoMsgContent = YuanbaoMsgContent()
) {
    companion object {
        /** Asal `_text_elem` — TIMTextElem. */
        fun text(text: String): YuanbaoMsgBodyElement =
            YuanbaoMsgBodyElement("TIMTextElem", YuanbaoMsgContent(text = text))
    }
}

private fun yuanbaoEncodeImageInfo(img: YuanbaoImageInfo): ByteArray {
    var buf = byteArrayOf()
    if (img.type != 0) buf += yuanbaoFieldVarint(1, img.type.toLong())
    if (img.size != 0L) buf += yuanbaoFieldVarint(2, img.size)
    if (img.width != 0) buf += yuanbaoFieldVarint(3, img.width.toLong())
    if (img.height != 0) buf += yuanbaoFieldVarint(4, img.height.toLong())
    if (img.url.isNotEmpty()) buf += yuanbaoFieldString(5, img.url)
    return buf
}

private fun yuanbaoEncodeMapEntry(key: String, value: String): ByteArray {
    var buf = byteArrayOf()
    if (key.isNotEmpty()) buf += yuanbaoFieldString(1, key)
    if (value.isNotEmpty()) buf += yuanbaoFieldString(2, value)
    return buf
}

/** MsgContent encode — asal `_encode_msg_content`. */
fun yuanbaoEncodeMsgContent(content: YuanbaoMsgContent): ByteArray {
    var buf = byteArrayOf()
    if (content.text.isNotEmpty()) buf += yuanbaoFieldString(1, content.text)
    if (content.uuid.isNotEmpty()) buf += yuanbaoFieldString(2, content.uuid)
    if (content.data.isNotEmpty()) buf += yuanbaoFieldString(4, content.data)
    if (content.desc.isNotEmpty()) buf += yuanbaoFieldString(5, content.desc)
    if (content.ext.isNotEmpty()) buf += yuanbaoFieldString(6, content.ext)
    if (content.sound.isNotEmpty()) buf += yuanbaoFieldString(7, content.sound)
    if (content.url.isNotEmpty()) buf += yuanbaoFieldString(10, content.url)
    if (content.fileName.isNotEmpty()) buf += yuanbaoFieldString(12, content.fileName)
    if (content.imageFormat != 0) buf += yuanbaoFieldVarint(3, content.imageFormat.toLong())
    if (content.index != 0L) buf += yuanbaoFieldVarint(9, content.index)
    if (content.fileSize != 0L) buf += yuanbaoFieldVarint(11, content.fileSize)
    for (img in content.imageInfoArray) buf += yuanbaoFieldMessage(8, yuanbaoEncodeImageInfo(img))
    for ((k, v) in content.extMap) buf += yuanbaoFieldMessage(999, yuanbaoEncodeMapEntry(k, v))
    return buf
}

/** MsgContent decode — asal `_decode_msg_content`. */
fun yuanbaoDecodeMsgContent(data: ByteArray): YuanbaoMsgContent {
    val fd = yuanbaoParseDict(data)
    val imgs = yuanbaoParseRepeated(fd, 8).map { d ->
        YuanbaoImageInfo(
            type = yuanbaoGetVarint(d, 1).toInt(),
            size = yuanbaoGetVarint(d, 2),
            width = yuanbaoGetVarint(d, 3).toInt(),
            height = yuanbaoGetVarint(d, 4).toInt(),
            url = yuanbaoGetString(d, 5)
        )
    }.filter { it.type != 0 || it.size != 0L || it.width != 0 || it.height != 0 || it.url.isNotEmpty() }
    val extMap = yuanbaoParseRepeated(fd, 999).mapNotNull { e ->
        val k = yuanbaoGetString(e, 1)
        if (k.isEmpty()) null else k to yuanbaoGetString(e, 2)
    }.toMap()
    return YuanbaoMsgContent(
        text = yuanbaoGetString(fd, 1),
        uuid = yuanbaoGetString(fd, 2),
        imageFormat = yuanbaoGetVarint(fd, 3).toInt(),
        data = yuanbaoGetString(fd, 4),
        desc = yuanbaoGetString(fd, 5),
        ext = yuanbaoGetString(fd, 6),
        sound = yuanbaoGetString(fd, 7),
        imageInfoArray = imgs,
        index = yuanbaoGetVarint(fd, 9),
        url = yuanbaoGetString(fd, 10),
        fileSize = yuanbaoGetVarint(fd, 11),
        fileName = yuanbaoGetString(fd, 12),
        extMap = extMap
    )
}

/** MsgBodyElement encode — asal `_encode_msg_body_element`. */
fun yuanbaoEncodeMsgBodyElement(element: YuanbaoMsgBodyElement): ByteArray {
    var buf = byteArrayOf()
    if (element.msgType.isNotEmpty()) buf += yuanbaoFieldString(1, element.msgType)
    val contentBytes = yuanbaoEncodeMsgContent(element.msgContent)
    if (contentBytes.isNotEmpty()) buf += yuanbaoFieldMessage(2, contentBytes)
    return buf
}

/** MsgBodyElement decode — asal `_decode_msg_body_element`. */
fun yuanbaoDecodeMsgBodyElement(data: ByteArray): YuanbaoMsgBodyElement {
    val fd = yuanbaoParseDict(data)
    val contentBytes = yuanbaoGetBytes(fd, 2)
    return YuanbaoMsgBodyElement(
        msgType = yuanbaoGetString(fd, 1),
        msgContent = if (contentBytes.isNotEmpty()) yuanbaoDecodeMsgContent(contentBytes) else YuanbaoMsgContent()
    )
}

// ---- ConnMsg layer ---------------------------------------------------------
// Head { uint32 cmd_type=1; string cmd=2; uint32 seq_no=3; string msg_id=4;
//        string module=5; bool need_ack=6; ... int32 status=10; }
// ConnMsg { Head head=1; bytes data=2; }

/** Decoded ConnMsg head. */
data class YuanbaoHead(
    val cmdType: Int = 0,
    val cmd: String = "",
    val seqNo: Long = 0,
    val msgId: String = "",
    val module: String = "",
    val needAck: Boolean = false,
    val status: Long = 0
)

/** Decoded ConnMsg. */
data class YuanbaoConnMsg(
    val msgType: Int = 0,
    val seqNo: Long = 0,
    val data: ByteArray = byteArrayOf(),
    val head: YuanbaoHead = YuanbaoHead()
)

/**
 * Field-table encoder — asal `_encode_parts`: parts = (field, kind, value).
 * kind: "S" hamesha string; "s" string sirf non-empty; "v" varint sirf non-zero;
 * "n" varint sirf non-null; "m" nested sirf non-empty; "b" repeated
 * MsgBodyElement; "t" LogInfoExt{1 trace_id} sirf non-empty.
 */
fun yuanbaoEncodeParts(parts: List<Triple<Int, String, Any?>>): ByteArray {
    var buf = byteArrayOf()
    for ((fn, kind, value) in parts) {
        when (kind) {
            "S" -> buf += yuanbaoFieldString(fn, value as? String ?: "")
            "s" -> {
                val s = value as? String ?: ""
                if (s.isNotEmpty()) buf += yuanbaoFieldString(fn, s)
            }
            "v" -> {
                val n = (value as? Number)?.toLong() ?: 0L
                if (n != 0L) buf += yuanbaoFieldVarint(fn, n)
            }
            "n" -> {
                if (value != null) buf += yuanbaoFieldVarint(fn, (value as Number).toLong())
            }
            "m" -> {
                val b = value as? ByteArray ?: byteArrayOf()
                if (b.isNotEmpty()) buf += yuanbaoFieldMessage(fn, b)
            }
            "b" -> {
                @Suppress("UNCHECKED_CAST")
                val body = value as? List<YuanbaoMsgBodyElement> ?: emptyList()
                for (el in body) buf += yuanbaoFieldMessage(fn, yuanbaoEncodeMsgBodyElement(el))
            }
            "t" -> {
                val traceId = value as? String ?: ""
                if (traceId.isNotEmpty()) {
                    buf += yuanbaoFieldMessage(fn, yuanbaoFieldString(1, traceId))
                }
            }
        }
    }
    return buf
}

private fun yuanbaoEncodeHead(
    cmdType: Int, cmd: String, seqNo: Long, msgId: String, module: String,
    needAck: Boolean = false, status: Long = 0
): ByteArray = yuanbaoEncodeParts(
    listOf(
        Triple(1, "v", cmdType),
        Triple(2, "s", cmd),
        Triple(3, "v", seqNo),
        Triple(4, "s", msgId),
        Triple(5, "s", module),
        Triple(6, "v", if (needAck) 1 else 0),
        Triple(10, "v", status)
    )
)

private fun yuanbaoDecodeHead(data: ByteArray): YuanbaoHead {
    val fd = yuanbaoParseDict(data)
    return YuanbaoHead(
        cmdType = yuanbaoGetVarint(fd, 1).toInt(),
        cmd = yuanbaoGetString(fd, 2),
        seqNo = yuanbaoGetVarint(fd, 3),
        msgId = yuanbaoGetString(fd, 4),
        module = yuanbaoGetString(fd, 5),
        needAck = yuanbaoGetVarint(fd, 6) != 0L,
        status = yuanbaoGetVarint(fd, 10)
    )
}

/** Poora ConnMsg encode — asal `encode_conn_msg_full`. */
fun yuanbaoEncodeConnMsgFull(
    cmdType: Int, cmd: String, seqNo: Long, msgId: String, module: String,
    data: ByteArray, needAck: Boolean = false
): ByteArray {
    var buf = yuanbaoFieldMessage(1, yuanbaoEncodeHead(cmdType, cmd, seqNo, msgId, module, needAck))
    if (data.isNotEmpty()) buf += yuanbaoFieldMessage(2, data)
    return buf
}

/** ConnMsg decode — asal `decode_conn_msg`. */
fun yuanbaoDecodeConnMsg(data: ByteArray): YuanbaoConnMsg {
    val fdict = yuanbaoParseDict(data)
    val head = yuanbaoDecodeHead(yuanbaoGetBytes(fdict, 1))
    return YuanbaoConnMsg(
        msgType = head.cmdType,
        seqNo = head.seqNo,
        data = yuanbaoGetBytes(fdict, 2),
        head = head
    )
}

private fun yuanbaoConnRequest(cmdType: Int, cmd: String, msgId: String, module: String, data: ByteArray = byteArrayOf()): ByteArray =
    yuanbaoEncodeConnMsgFull(cmdType, cmd, YuanbaoSeq.next().toLong(), msgId, module, data)

/** Business body ko ConnMsg me lapeto — asal `encode_biz_msg`. */
fun yuanbaoEncodeBizMsg(service: String, method: String, reqId: String, body: ByteArray): ByteArray =
    yuanbaoConnRequest(YuanbaoCmdType.REQUEST, method, reqId, service, body)

/** ConnMsg se business frame nikalo — asal `decode_biz_msg`. */
data class YuanbaoBizMsg(
    val service: String = "",
    val method: String = "",
    val reqId: String = "",
    val body: ByteArray = byteArrayOf(),
    val isResponse: Boolean = false,
    val head: YuanbaoHead = YuanbaoHead()
)

fun yuanbaoDecodeBizMsg(data: ByteArray): YuanbaoBizMsg {
    val result = yuanbaoDecodeConnMsg(data)
    val head = result.head
    return YuanbaoBizMsg(
        service = head.module,
        method = head.cmd,
        reqId = head.msgId,
        body = result.data,
        isResponse = head.cmdType == YuanbaoCmdType.RESPONSE,
        head = head
    )
}

private fun yuanbaoBizRequest(method: String, prefix: String, body: ByteArray, msgId: String = ""): ByteArray {
    val id = msgId.ifEmpty { "${prefix}_${YuanbaoSeq.next()}" }
    return yuanbaoEncodeBizMsg(YUANBAO_BIZ_PKG, method, id, body)
}

// ---- Inbound push ----------------------------------------------------------

/** Recall entry — ImMsgSeq{1 msg_seq, 2 msg_id}. */
data class YuanbaoRecallEntry(val msgSeq: Long = 0, val msgId: String = "")

/** Decoded InboundMessagePush. */
data class YuanbaoInboundPush(
    val callbackCommand: String = "",
    val fromAccount: String = "",
    val toAccount: String = "",
    val senderNickname: String = "",
    val groupId: String = "",
    val groupCode: String = "",
    val groupName: String = "",
    val msgSeq: Long = 0,
    val msgRandom: Long = 0,
    val msgTime: Long = 0,
    val msgKey: String = "",
    val msgId: String = "",
    val msgBody: List<YuanbaoMsgBodyElement> = emptyList(),
    val cloudCustomData: String = "",
    val eventTime: Long = 0,
    val botOwnerId: String = "",
    val recallMsgSeqList: List<YuanbaoRecallEntry>? = null,
    val clawMsgType: Long = 0,
    val privateFromGroupCode: String = "",
    val traceId: String = ""
)

/** InboundMessagePush decode — asal `decode_inbound_push`; fail par null. */
fun yuanbaoDecodeInboundPush(data: ByteArray): YuanbaoInboundPush? {
    return try {
        val fd = yuanbaoParseDict(data)
        val recall = yuanbaoParseRepeated(fd, 17).map { d ->
            YuanbaoRecallEntry(msgSeq = yuanbaoGetVarint(d, 1), msgId = yuanbaoGetString(d, 2))
        }.ifEmpty { null }
        val traceBytes = yuanbaoGetBytes(fd, 20)
        YuanbaoInboundPush(
            callbackCommand = yuanbaoGetString(fd, 1),
            fromAccount = yuanbaoGetString(fd, 2),
            toAccount = yuanbaoGetString(fd, 3),
            senderNickname = yuanbaoGetString(fd, 4),
            groupId = yuanbaoGetString(fd, 5),
            groupCode = yuanbaoGetString(fd, 6),
            groupName = yuanbaoGetString(fd, 7),
            msgSeq = yuanbaoGetVarint(fd, 8),
            msgRandom = yuanbaoGetVarint(fd, 9),
            msgTime = yuanbaoGetVarint(fd, 10),
            msgKey = yuanbaoGetString(fd, 11),
            msgId = yuanbaoGetString(fd, 12),
            msgBody = yuanbaoGetRepeatedBytes(fd, 13).map { yuanbaoDecodeMsgBodyElement(it) },
            cloudCustomData = yuanbaoGetString(fd, 14),
            eventTime = yuanbaoGetVarint(fd, 15),
            botOwnerId = yuanbaoGetString(fd, 16),
            recallMsgSeqList = recall,
            clawMsgType = yuanbaoGetVarint(fd, 18),
            privateFromGroupCode = yuanbaoGetString(fd, 19),
            traceId = if (traceBytes.isNotEmpty()) yuanbaoGetString(yuanbaoParseDict(traceBytes), 1) else ""
        )
    } catch (e: Exception) {
        null
    }
}

// ---- WeChat forwarded chat-history (ForwardMsgData) ------------------------
// ext_map["wexin_forward_msg_<id>_<userid>"] = base64(ForwardMsgData protobuf).
// ForwardMsgData { sub_type=1; begin_time=2; end_time=3; nick_name=4; msg=5 repeated }
// ForwardMsg { sender=1; time=2; plainText=3; msgContent=4 repeated }
// MsgContent { type=1 (1=TEXT, 2=MULTIMEDIA, 3=nested); text=2; multimedia=3 repeated }
// Multimedia { type=1; url=2; file_name=4; file_size=5; width=6; height=7; media_id=15; res_type=24 }

/** Forwarded record ke andar ek multimedia entry. */
data class YuanbaoForwardMultimedia(
    val type: String = "",
    val url: String = "",
    val fileName: String = "",
    val fileSize: Long = 0,
    val mediaId: String = ""
)

/** Forwarded record ke andar ek MsgContent. */
data class YuanbaoForwardMsgContent(
    val type: Long = 0,
    val text: String = "",
    val multimedia: List<YuanbaoForwardMultimedia> = emptyList()
)

/** Ek forwarded message record. */
data class YuanbaoForwardMsg(
    val sender: String = "",
    val time: Long = 0,
    val plainText: String = "",
    val msgContent: List<YuanbaoForwardMsgContent> = emptyList()
)

/** Poora ForwardMsgData. */
data class YuanbaoForwardMsgData(
    val subType: Long = 0,
    val beginTime: Long = 0,
    val endTime: Long = 0,
    val nickName: String = "",
    val msg: List<YuanbaoForwardMsg> = emptyList()
)

private fun yuanbaoDecodeForwardMsgContent(data: ByteArray): YuanbaoForwardMsgContent {
    val fd = yuanbaoParseDict(data)
    val multimedia = yuanbaoParseRepeated(fd, 3).map { d ->
        YuanbaoForwardMultimedia(
            type = yuanbaoGetString(d, 1),
            url = yuanbaoGetString(d, 2),
            fileName = yuanbaoGetString(d, 4),
            fileSize = yuanbaoGetVarint(d, 5),
            mediaId = yuanbaoGetString(d, 15)
        )
    }
    return YuanbaoForwardMsgContent(
        type = yuanbaoGetVarint(fd, 1),
        text = yuanbaoGetString(fd, 2),
        multimedia = multimedia
    )
}

private fun yuanbaoDecodeForwardMsg(fd: Map<Int, List<YuanbaoProtoField>>): YuanbaoForwardMsg =
    YuanbaoForwardMsg(
        sender = yuanbaoGetString(fd, 1),
        time = yuanbaoGetVarint(fd, 2),
        plainText = yuanbaoGetString(fd, 3),
        msgContent = yuanbaoGetRepeatedBytes(fd, 4).map { yuanbaoDecodeForwardMsgContent(it) }
    )

/** ForwardMsgData decode — asal `decode_forward_msg_data`; fail par null. */
fun yuanbaoDecodeForwardMsgData(data: ByteArray): YuanbaoForwardMsgData? {
    return try {
        val fd = yuanbaoParseDict(data)
        YuanbaoForwardMsgData(
            subType = yuanbaoGetVarint(fd, 1),
            beginTime = yuanbaoGetVarint(fd, 2),
            endTime = yuanbaoGetVarint(fd, 3),
            nickName = yuanbaoGetString(fd, 4),
            msg = yuanbaoParseRepeated(fd, 5).map { yuanbaoDecodeForwardMsg(it) }
        )
    } catch (e: Exception) {
        null
    }
}

// ---- Outbound encoding -----------------------------------------------------

/**
 * SendC2CMessageReq — asal `encode_send_c2c_message`. msg_id req_id bhi
 * hota hai; group_code "group se aaya private chat" case me bharta hai.
 */
fun yuanbaoEncodeSendC2cMessage(
    toAccount: String,
    msgBody: List<YuanbaoMsgBodyElement>,
    fromAccount: String,
    msgId: String = "",
    msgRandom: Long = 0,
    msgSeq: Long? = null,
    groupCode: String = "",
    traceId: String = ""
): ByteArray = yuanbaoBizRequest(
    "send_c2c_message", "c2c",
    yuanbaoEncodeParts(
        listOf(
            Triple(1, "s", msgId),
            Triple(2, "S", toAccount),
            Triple(3, "s", fromAccount),
            Triple(4, "v", msgRandom),
            Triple(5, "b", msgBody),
            Triple(6, "s", groupCode),
            Triple(7, "n", msgSeq),
            Triple(8, "t", traceId)
        )
    ),
    msgId
)

/**
 * SendGroupMessageReq — asal `encode_send_group_message`.
 * ref_msg_id = quoted message.
 */
fun yuanbaoEncodeSendGroupMessage(
    groupCode: String,
    msgBody: List<YuanbaoMsgBodyElement>,
    fromAccount: String,
    msgId: String = "",
    toAccount: String = "",
    random: String = "",
    msgSeq: Long? = null,
    refMsgId: String = "",
    traceId: String = ""
): ByteArray = yuanbaoBizRequest(
    "send_group_message", "grp",
    yuanbaoEncodeParts(
        listOf(
            Triple(1, "s", msgId),
            Triple(2, "S", groupCode),
            Triple(3, "s", fromAccount),
            Triple(4, "s", toAccount),
            Triple(5, "s", random),
            Triple(6, "b", msgBody),
            Triple(7, "s", refMsgId),
            Triple(8, "n", msgSeq),
            Triple(9, "t", traceId)
        )
    ),
    msgId
)

// ---- AuthBind / Ping / PushAck ---------------------------------------------

/**
 * auth-bind request — asal `encode_auth_bind`.
 * AuthBindReq: 1 biz_id, 2 auth_info (AuthInfo{1 uid, 2 source, 3 token}),
 * 3 device_info (DeviceInfo{1 app_version, 2 app_operation_system,
 * 10 instance_id, 24 bot_version}), 5 env_name.
 */
fun yuanbaoEncodeAuthBind(
    bizId: String,
    uid: String,
    source: String,
    token: String,
    msgId: String,
    appVersion: String = "",
    operationSystem: String = "",
    botVersion: String = "",
    routeEnv: String = ""
): ByteArray {
    val devBuf = yuanbaoEncodeParts(
        listOf(
            Triple(1, "s", appVersion),
            Triple(2, "s", operationSystem),
            Triple(10, "S", YUANBAO_HERMES_INSTANCE_ID.toString()),
            Triple(24, "s", botVersion)
        )
    )
    val authInfo = yuanbaoFieldString(1, uid) + yuanbaoFieldString(2, source) + yuanbaoFieldString(3, token)
    val reqBuf = yuanbaoEncodeParts(
        listOf(
            Triple(1, "S", bizId),
            Triple(2, "m", authInfo),
            Triple(3, "m", devBuf),
            Triple(5, "s", routeEnv)
        )
    )
    return yuanbaoConnRequest(YuanbaoCmdType.REQUEST, YuanbaoCmd.AUTH_BIND, msgId, YuanbaoModule.CONN_ACCESS, reqBuf)
}

/** Ping request — asal `encode_ping` (PingReq khaali message hai). */
fun yuanbaoEncodePing(msgId: String): ByteArray =
    yuanbaoConnRequest(YuanbaoCmdType.REQUEST, YuanbaoCmd.PING, msgId, YuanbaoModule.CONN_ACCESS)

/** Push ACK — asal `encode_push_ack` (asal head ke cmd/msg_id/module echo). */
fun yuanbaoEncodePushAck(originalHead: YuanbaoHead): ByteArray =
    yuanbaoConnRequest(YuanbaoCmdType.PUSH_ACK, originalHead.cmd, originalHead.msgId, originalHead.module)

// ---- Heartbeat / group info / member list ----------------------------------

/** SendPrivateHeartbeatReq — asal `encode_send_private_heartbeat`. */
fun yuanbaoEncodeSendPrivateHeartbeat(
    fromAccount: String,
    toAccount: String,
    heartbeat: Int = YUANBAO_HEARTBEAT_RUNNING
): ByteArray = yuanbaoBizRequest(
    "send_private_heartbeat", "hb_priv",
    yuanbaoFieldString(1, fromAccount) + yuanbaoFieldString(2, toAccount) + yuanbaoFieldVarint(3, heartbeat.toLong())
)

/** SendGroupHeartbeatReq — asal `encode_send_group_heartbeat` (send_time ms; 0 = abhi). */
fun yuanbaoEncodeSendGroupHeartbeat(
    fromAccount: String,
    groupCode: String,
    heartbeat: Int = YUANBAO_HEARTBEAT_RUNNING,
    sendTime: Long = 0
): ByteArray {
    val ts = if (sendTime != 0L) sendTime else System.currentTimeMillis()
    val buf = yuanbaoFieldString(1, fromAccount) + yuanbaoFieldString(2, "") +
        yuanbaoFieldString(3, groupCode) + yuanbaoFieldVarint(4, ts) + yuanbaoFieldVarint(5, heartbeat.toLong())
    return yuanbaoBizRequest("send_group_heartbeat", "hb_grp", buf)
}

/** QueryGroupInfoReq — asal `encode_query_group_info`. */
fun yuanbaoEncodeQueryGroupInfo(groupCode: String): ByteArray =
    yuanbaoBizRequest("query_group_info", "qgi", yuanbaoFieldString(1, groupCode))

/** QueryGroupInfoRsp — asal `decode_query_group_info_rsp`; fail par null. */
data class YuanbaoGroupInfo(
    val code: Long = 0,
    val message: String = "",
    val groupName: String = "",
    val ownerId: String = "",
    val ownerNickname: String = "",
    val memberCount: Long = 0
)

fun yuanbaoDecodeQueryGroupInfoRsp(data: ByteArray): YuanbaoGroupInfo? {
    return try {
        val fd = yuanbaoParseDict(data)
        val giEntries = fd[3] ?: emptyList()
        val giBytes = giEntries.firstOrNull()?.value as? ByteArray ?: byteArrayOf()
        val gi = if (giBytes.isNotEmpty()) yuanbaoParseDict(giBytes) else emptyMap()
        YuanbaoGroupInfo(
            code = yuanbaoGetVarint(fd, 1),
            message = yuanbaoGetString(fd, 2),
            groupName = yuanbaoGetString(gi, 1),
            ownerId = yuanbaoGetString(gi, 2),
            ownerNickname = yuanbaoGetString(gi, 3),
            memberCount = yuanbaoGetVarint(gi, 4)
        )
    } catch (e: Exception) {
        null
    }
}

/** GetGroupMemberListReq — asal `encode_get_group_member_list`. */
fun yuanbaoEncodeGetGroupMemberList(groupCode: String, offset: Int = 0, limit: Int = 200): ByteArray {
    var buf = yuanbaoFieldString(1, groupCode)
    if (offset != 0) buf += yuanbaoFieldVarint(2, offset.toLong())
    buf += yuanbaoFieldVarint(3, limit.toLong())
    return yuanbaoBizRequest("get_group_member_list", "gml", buf)
}

/** Group member — MemberInfo{1 user_id, 2 nickname, 3 role, 4 join_time, 5 name_card}. */
data class YuanbaoGroupMember(
    val userId: String = "",
    val nickname: String = "",
    /** 0=member, 1=admin, 2=owner — khaali hone par bhi rakha jata hai (asal jaisa). */
    val role: Long = 0,
    val joinTime: Long = 0,
    val nameCard: String = ""
)

/** GetGroupMemberListRsp — asal `decode_get_group_member_list_rsp`; fail par null. */
data class YuanbaoGroupMemberList(
    val code: Long = 0,
    val message: String = "",
    val members: List<YuanbaoGroupMember> = emptyList(),
    val nextOffset: Long = 0,
    val isComplete: Boolean = false
)

fun yuanbaoDecodeGetGroupMemberListRsp(data: ByteArray): YuanbaoGroupMemberList? {
    return try {
        val fd = yuanbaoParseDict(data)
        val members = yuanbaoParseRepeated(fd, 3).map { m ->
            YuanbaoGroupMember(
                userId = yuanbaoGetString(m, 1),
                nickname = yuanbaoGetString(m, 2),
                role = yuanbaoGetVarint(m, 3),
                joinTime = yuanbaoGetVarint(m, 4),
                nameCard = yuanbaoGetString(m, 5)
            )
        }
        YuanbaoGroupMemberList(
            code = yuanbaoGetVarint(fd, 1),
            message = yuanbaoGetString(fd, 2),
            members = members,
            nextOffset = yuanbaoGetVarint(fd, 4),
            isComplete = yuanbaoGetVarint(fd, 5) != 0L
        )
    } catch (e: Exception) {
        null
    }
}

/** BIND_ACK se connectId nikalo — asal `_extract_connect_id`; fail par null. */
fun yuanbaoExtractConnectId(decodedMsg: YuanbaoConnMsg): String? {
    val data = decodedMsg.data
    if (data.isEmpty()) return null
    return try {
        val fd = yuanbaoParseDict(data)
        val code = yuanbaoGetVarint(fd, 1)
        if (code != 0L) return null
        yuanbaoGetString(fd, 3).ifEmpty { null }
    } catch (e: Exception) {
        null
    }
}
