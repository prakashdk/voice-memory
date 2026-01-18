package com.example.voice_memory

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlin.math.sqrt

class AudioRecordingService : Service() {

    companion object {
        private const val TAG = "AudioRecordingService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "audio_recording_channel"
        private const val CHANNEL_NAME = "Audio Recording"
        
        // Audio configuration
        private const val SAMPLE_RATE = 16000 // 16 kHz
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        
        // Spike detection threshold (RMS amplitude)
        // Tuned for 16-bit PCM: typical speech ~1000-3000, silence ~50-200
        private const val SPIKE_THRESHOLD = 1500.0
        
        // Hysteresis: cooldown period to avoid rapid toggling (in buffer reads)
        private const val HYSTERESIS_BUFFER_COUNT = 5
    }
    
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private var isRecording = false
    
    // Reusable buffer to avoid allocations in loop
    private lateinit var audioBuffer: ShortArray
    private var bufferSize: Int = 0
    
    // Hysteresis state
    private var buffersSinceLastSpike = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Start foreground service with notification
        startForeground(NOTIFICATION_ID, createNotification())
        
        // Initialize and start audio recording
        initializeAudioRecord()
        startAudioProcessing()
        
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAudioProcessing()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }
    
    private fun initializeAudioRecord() {
        try {
            // Calculate buffer size: use 2x minimum for smoother processing
            // Larger buffer = less frequent reads = lower CPU overhead
            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT
            )
            
            if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
                Log.e(TAG, "Invalid buffer size")
                return
            }
            
            bufferSize = minBufferSize * 2
            audioBuffer = ShortArray(bufferSize)
            
            Log.d(TAG, "Buffer size: $bufferSize samples (${bufferSize * 2} bytes)")
            
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
            
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord not initialized")
                audioRecord = null
            } else {
                Log.d(TAG, "AudioRecord initialized successfully")
            }
            
        } catch (e: SecurityException) {
            Log.e(TAG, "Permission denied for microphone", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize AudioRecord", e)
        }
    }
    
    private fun startAudioProcessing() {
        if (audioRecord == null) {
            Log.e(TAG, "Cannot start: AudioRecord not initialized")
            return
        }
        
        isRecording = true
        
        audioThread = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            
            try {
                audioRecord?.startRecording()
                Log.d(TAG, "Audio recording started")
                
                processAudioLoop()
                
            } catch (e: Exception) {
                Log.e(TAG, "Error in audio processing", e)
            } finally {
                try {
                    audioRecord?.stop()
                    Log.d(TAG, "Audio recording stopped")
                } catch (e: Exception) {
                    Log.e(TAG, "Error stopping AudioRecord", e)
                }
            }
        }.apply {
            name = "AudioProcessingThread"
            start()
        }
    }
    
    private fun processAudioLoop() {
        while (isRecording) {
            // Read audio data into reusable buffer (no allocation)
            val samplesRead = audioRecord?.read(audioBuffer, 0, bufferSize) ?: 0
            
            if (samplesRead > 0) {
                // Compute RMS (Root Mean Square) for energy level
                val rms = computeRMS(audioBuffer, samplesRead)
                
                // Spike detection with hysteresis
                detectSpike(rms)
            } else if (samplesRead < 0) {
                Log.e(TAG, "Read error: $samplesRead")
                break
            }
        }
    }
    
    private fun computeRMS(buffer: ShortArray, length: Int): Double {
        // RMS = sqrt(sum(x^2) / n)
        // Measures the "energy" or "loudness" of the audio signal
        var sum = 0.0
        for (i in 0 until length) {
            val sample = buffer[i].toDouble()
            sum += sample * sample
        }
        return sqrt(sum / length)
    }
    
    private fun detectSpike(rms: Double) {
        if (rms > SPIKE_THRESHOLD) {
            // Only log if enough buffers have passed since last spike
            // This prevents spam logging during continuous speech
            if (buffersSinceLastSpike >= HYSTERESIS_BUFFER_COUNT) {
                Log.d(TAG, "AUDIO_SPIKE_DETECTED - RMS: %.2f".format(rms))
                buffersSinceLastSpike = 0
            }
        } else {
            // Increment cooldown counter
            buffersSinceLastSpike++
        }
    }
    
    private fun stopAudioProcessing() {
        isRecording = false
        
        // Wait for thread to finish
        audioThread?.join(1000)
        audioThread = null
        
        // Release AudioRecord resources
        try {
            audioRecord?.release()
            audioRecord = null
            Log.d(TAG, "AudioRecord released")
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing AudioRecord", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background audio recording service"
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Memory")
            .setContentText("Recording service ready")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }
}
