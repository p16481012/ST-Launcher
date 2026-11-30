package app.tavernbridge.launcher.data

import java.io.InputStream
import java.io.OutputStream

/** Shared with the Termux filename grammar. Transfer never accepts an arbitrary path. */
internal object BackupTransferPolicy {
    private val fileName = Regex("SillyTavern-Launcher-[0-9]{8}-[0-9]{6}(-[0-9]+)?( \\([0-9]+\\))*\\.zip")

    fun validFileName(value: String): Boolean = value.length <= 255 && fileName.matches(value)

    fun validateSource(expectedName: String, expectedSize: Long, actualName: String, actualSize: Long) {
        require(validFileName(expectedName) && expectedSize >= 4) { "백업 목록을 새로 고친 뒤 다시 선택해 주세요." }
        require(actualName == expectedName) { "선택한 백업과 이름이 다릅니다. $expectedName 파일을 선택해 주세요." }
        require(actualSize < 0 || actualSize == expectedSize) { "선택한 ZIP의 실제 크기가 백업과 달라요. 원본 백업 파일인지 확인해 주세요." }
    }

    /** OpenableColumns.SIZE can be stale even for a local Download. Inspect the opened
     * asset, which can be a subrange or a pipe; never share a pipe of unverified length. */
    fun checkOpenedZip(expectedSize: Long, openedLength: Long, input: InputStream, checkpoint: () -> Unit) {
        require(expectedSize >= 4 && (openedLength < 0 || openedLength == expectedSize)) {
            "선택한 ZIP의 실제 크기가 백업과 달라요. 원본 백업 파일인지 확인해 주세요."
        }
        val magic = ByteArray(4)
        for (i in magic.indices) {
            checkpoint()
            val next = input.read()
            require(next >= 0) { "ZIP 파일이 잘렸어요. 원본을 다시 선택해 주세요." }
            magic[i] = next.toByte()
        }
        require(validZipSignature(magic)) { "ZIP 백업이 아닙니다. 선택한 파일을 확인해 주세요." }
        if (openedLength >= 0) return
        val buffer = ByteArray(64 * 1024)
        var left = expectedSize - 4
        while (left > 0) {
            checkpoint()
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            require(n > 0) { "선택한 ZIP을 끝까지 읽지 못했어요. 원본 백업 파일인지 확인해 주세요." }
            left -= n
        }
        checkpoint()
        require(input.read() < 0) { "선택한 ZIP의 실제 크기가 백업보다 커요. 원본 백업 파일인지 확인해 주세요." }
    }

    fun validZipSignature(bytes: ByteArray): Boolean = bytes.size == 4 && bytes[0] == 0x50.toByte() &&
        bytes[1] == 0x4b.toByte() && ((bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) ||
        (bytes[2] == 5.toByte() && bytes[3] == 6.toByte()))

    /** Bounded memory, Long counters; never write past the selected archive's known size. */
    fun copy(
        input: InputStream,
        output: OutputStream,
        expectedSize: Long,
        checkpoint: () -> Unit = {},
        onProgress: (Long) -> Unit = {},
    ): Long {
        require(expectedSize >= 4) { "백업 파일 크기를 확인할 수 없습니다." }
        val buffer = ByteArray(128 * 1024)
        var copied = 0L
        var emptyReads = 0
        onProgress(0)
        while (true) {
            checkpoint()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                check(++emptyReads < 16) { "파일 제공 앱이 데이터를 보내지 않습니다. 다시 선택해 주세요." }
                continue
            }
            emptyReads = 0
            check(count.toLong() <= expectedSize - copied) { "복사하는 동안 원본 파일 크기가 바뀌었습니다." }
            checkpoint()
            output.write(buffer, 0, count)
            copied += count
            onProgress(copied)
        }
        check(copied == expectedSize) { "원본을 끝까지 읽지 못했습니다. 백업 파일을 다시 선택해 주세요." }
        checkpoint()
        output.flush()
        checkpoint()
        return copied
    }
}
