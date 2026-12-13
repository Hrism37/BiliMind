package com.bilimind.data.media.demux

/**
 * MP4 / fMP4 的 box 头。所有偏移都是**相对源文件起始**的绝对字节偏移，
 * 不是相对父容器的偏移——因为最终要拿 [AacFrame.offset] 直接去文件里 seek，
 * 中途再换算一次父子偏移很容易算错，且错了极难定位。
 */
internal class BoxHeader(
    val type: String,
    /** 头部长度：普通 box 8 字节，`size == 1` 的 largesize box 16 字节。 */
    val headerSize: Int,
    val start: Long,
    val payloadStart: Long,
    val end: Long,
) {
    val payloadSize: Long get() = end - payloadStart

    override fun toString(): String = "$type@$start..$end"
}

/**
 * box 树的低位读取工具。
 *
 * 分成两套入口是刻意的：
 * - [topLevelBoxes] 面向 [ByteSource]（可能几百 MB，只读 16 字节头逐个前进，不整读文件）；
 * - [childBoxes] 面向内存里的 `ByteArray`（一根 moof 只有几 KB，读进内存后
 *   用下标游标连续解析，避免上千次 `seek + read` 把 RandomAccessFile 打爆）。
 *
 * 两套都遵守同一组容错规则（与 `bilimind-research/proto/fm4p_demux.py` 的实测行为一致）：
 * 1. `size == 1` 时后面 8 字节才是真实长度（largesize），头变成 16 字节；
 * 2. `size == 0` 表示「延伸到容器末尾」（只在最后一种 box 上合法）；
 * 3. 长度非法（< 头部长度、或越过容器末尾）时**停止遍历当前容器并告警**，
 *    绝不抛异常把整个文件判死——B 站 m4s 尾部偶有多余填充字节。
 */
internal object BoxReader {

    /** 无名/未知 box 直接按 size 跳过，这正是 [topLevelBoxes] 天然行为。 */
    fun topLevelBoxes(source: ByteSource): List<BoxHeader> {
        val out = ArrayList<BoxHeader>()
        var cursor = 0L
        while (cursor + 8 <= source.size) {
            val head = source.readAt(cursor, 16)
            if (head.size < 8) break
            val header = decodeHeader(head, cursor, source.size) ?: break
            out += header
            if (header.end <= cursor) break
            cursor = header.end
        }
        return out
    }

    /**
     * 遍历内存缓冲区 [buf] 中 [from, until) 区间内的子 box。
     * [base] 是 `buf[0]` 在源文件里的绝对偏移，用来把下标还原成文件偏移。
     */
    fun childBoxes(buf: ByteArray, from: Int, until: Int, base: Long): List<BoxHeader> {
        val out = ArrayList<BoxHeader>()
        var pos = from
        val end = minOf(until, buf.size)
        while (pos + 8 <= end) {
            val header = decodeHeaderAt(buf, pos, base, end)
            if (header == null) {
                // 遇到坏 box：记下就停。真实 m4s 的 mdat 之后偶尔有 4~8 字节对齐填充，
                // 直接抛异常会让 40 分钟里只有最后几百字节坏的文件整条链路失败。
                break
            }
            out += header
            if (header.end <= header.start) break
            pos = (header.end - base).toInt()
        }
        return out
    }

    fun child(buf: ByteArray, parent: BoxHeader, base: Long): List<BoxHeader> =
        childBoxes(buf, (parent.payloadStart - base).toInt(), (parent.end - base).toInt(), base)

    /** 按类型找直接子 box，多个同名时取第一个。 */
    fun firstChild(buf: ByteArray, parent: BoxHeader, base: Long, type: String): BoxHeader? =
        child(buf, parent, base).firstOrNull { it.type == type }

    /** 按名字链逐层下钻，例如 `listOf("trak","mdia","minf")`。 */
    fun path(buf: ByteArray, root: BoxHeader, base: Long, names: List<String>): BoxHeader? {
        var current = root
        for (name in names) {
            current = firstChild(buf, current, base, name) ?: return null
        }
        return current
    }

    fun payload(buf: ByteArray, box: BoxHeader, base: Long): ByteArray =
        buf.copyOfRange((box.payloadStart - base).toInt(), (box.end - base).toInt())

    // ------------------------------------------------------------------ 基础读取
    //
    // 全部返回 Long：MP4 里的 u32 有一半字段（offset / duration）在 >2GB 样本上会越界成负数，
    // 用 Int 接会在边界上静默翻负号，之后表现为"跳到文件开头"这种看起来无关的 bug。

    fun u8(buf: ByteArray, pos: Int): Int = buf[pos].toInt() and 0xFF

    fun u16(buf: ByteArray, pos: Int): Int = (u8(buf, pos) shl 8) or u8(buf, pos + 1)

    fun u32(buf: ByteArray, pos: Int): Long =
        (u8(buf, pos).toLong() shl 24) or
            (u8(buf, pos + 1).toLong() shl 16) or
            (u8(buf, pos + 2).toLong() shl 8) or
            u8(buf, pos + 3).toLong()

    fun i32(buf: ByteArray, pos: Int): Int = u32(buf, pos).toInt()

    fun u64(buf: ByteArray, pos: Int): Long = (u32(buf, pos) shl 32) or u32(buf, pos + 4)

    fun fourCC(buf: ByteArray, pos: Int): String =
        String(buf, pos, 4, Charsets.US_ASCII)

    // ------------------------------------------------------------------ 内部实现

    private fun decodeHeader(head: ByteArray, at: Long, containerEnd: Long): BoxHeader? {
        if (head.size < 8) return null
        var size = u32(head, 0)
        var headerSize = 8
        val type = fourCC(head, 4)
        if (size == 1L) {
            if (head.size < 16) return null
            size = u64(head, 8)
            headerSize = 16
        } else if (size == 0L) {
            size = containerEnd - at
        }
        if (size < headerSize) return null
        val end = at + size
        return BoxHeader(type, headerSize, at, at + headerSize, minOf(end, containerEnd)).let { box ->
            // size 声明越过容器末尾说明文件被截断：裁到末页，让已完整的部分仍可用。
            if (box.end <= box.start) null else box
        }
    }

    private fun decodeHeaderAt(buf: ByteArray, pos: Int, base: Long, containerEnd: Int): BoxHeader? {
        if (pos + 8 > buf.size) return null
        var size = u32(buf, pos)
        var headerSize = 8
        val type = fourCC(buf, pos + 4)
        if (size == 1L) {
            if (pos + 16 > buf.size) return null
            size = u64(buf, pos + 8)
            headerSize = 16
        } else if (size == 0L) {
            size = (containerEnd - pos).toLong()
        }
        // 类型必须是可打印 ASCII；否则说明已经把 payload 误当 box 解析了（偏移算错的典型征兆）。
        if (!type.all { it.code in 0x20..0x7E }) return null
        if (size < headerSize) return null
        val absStart = base + pos
        val absEnd = absStart + size
        val limit = base + containerEnd
        if (absStart + headerSize > limit) return null
        return BoxHeader(type, headerSize, absStart, absStart + headerSize, minOf(absEnd, limit))
    }
}
