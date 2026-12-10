package no.oktodrive.app

internal class SpeexTx(suppressionDb: Int) : AutoCloseable {
    private var handle: Long

    init {
        System.loadLibrary("oktodrive_speex")
        handle = open(suppressionDb)
        check(handle != 0L) { "SpeexDSP initialization failed" }
    }

    fun process(pcm: ByteArray) = filter(handle, pcm)

    override fun close() {
        destroy(handle)
        handle = 0
    }

    private external fun open(suppressionDb: Int): Long
    private external fun filter(handle: Long, pcm: ByteArray)
    private external fun destroy(handle: Long)
}
