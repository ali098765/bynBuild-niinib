package com.alad.app.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log

class AudioCaptureManager {
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var isRecording = false
    @Volatile private var captureThread: Thread? = null
    private val lifecycleLock = Any()

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        val MIN_BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        const val CHUNK_SIZE = 320 // 10ms of 16kHz 16-bit mono PCM
    }

    @SuppressLint("MissingPermission")
    fun startCapture(mediaProjection: MediaProjection, appUid: Int, onAudioData: (ByteArray) -> Unit) {
        synchronized(lifecycleLock) {
            if (isRecording) return

            try {
                val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

                if (appUid > 0) {
                    configBuilder.excludeUid(appUid)
                }

                val config = configBuilder.build()
                val format = AudioFormat.Builder()
                    .setEncoding(AUDIO_FORMAT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_CONFIG)
                    .build()

                val bufferSize = maxOf(MIN_BUFFER_SIZE, CHUNK_SIZE * 4)
                val recorder = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setAudioPlaybackCaptureConfig(config)
                    .setBufferSizeInBytes(bufferSize)
                    .build()

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord failed to initialize! State: ${recorder.state}")
                    recorder.release()
                    return
                }

                recorder.startRecording()
                audioRecord = recorder
                isRecording = true
                Log.d(TAG, "AudioPlaybackCapture started at ${SAMPLE_RATE}Hz; chunk=${CHUNK_SIZE} bytes")

                val reader = Thread({
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    val buffer = ByteArray(CHUNK_SIZE)
                    var chunksRead = 0
                    try {
                        while (isRecording && !Thread.currentThread().isInterrupted) {
                            val activeRecorder = audioRecord ?: break
                            val read = activeRecorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                            when {
                                read > 0 -> {
                                    chunksRead++
                                    try {
                                        onAudioData(buffer.copyOf(read))
                                    } catch (callbackError: Exception) {
                                        Log.e(TAG, "Audio data callback failed", callbackError)
                                    }
                                    if (chunksRead % 500 == 0) {
                                        Log.d(TAG, "Captured $chunksRead audio chunks")
                                    }
                                }
                                read == 0 -> Thread.yield()
                                read == AudioRecord.ERROR_DEAD_OBJECT -> {
                                    Log.e(TAG, "AudioRecord became unavailable (ERROR_DEAD_OBJECT)")
                                    break
                                }
                                read < 0 -> {
                                    if (isRecording) Log.w(TAG, "AudioRecord read failed: $read")
                                    break
                                }
                            }
                        }
                    } catch (readError: Exception) {
                        if (isRecording) Log.e(TAG, "Audio capture reader failed", readError)
                    } finally {
                        isRecording = false
                    }
                }, "AudioCaptureThread")

                captureThread = reader
                reader.start()
            } catch (e: Exception) {
                isRecording = false
                audioRecord?.release()
                audioRecord = null
                captureThread = null
                Log.e(TAG, "Error starting capture", e)
            }
        }
    }

    fun stopCapture() {
        val recorder: AudioRecord?
        val reader: Thread?
        synchronized(lifecycleLock) {
            isRecording = false
            recorder = audioRecord
            reader = captureThread
            try {
                recorder?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping AudioRecord", e)
            }
        }

        reader?.interrupt()
        if (reader != null && reader !== Thread.currentThread()) {
            try {
                reader.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        synchronized(lifecycleLock) {
            try {
                recorder?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing AudioRecord", e)
            }
            if (audioRecord === recorder) audioRecord = null
            if (captureThread === reader) captureThread = null
        }
    }
}
