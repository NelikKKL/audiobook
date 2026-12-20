package com.example.audiobook.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.audiobook.MainActivity
import com.example.audiobook.data.Book
import com.example.audiobook.data.BookStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Foreground-сервис: читает книгу системным TextToSpeech (оффлайн-голоса),
 * показывает уведомление с кнопками и поддерживает медиа-кнопки/гарнитуру.
 * Единица воспроизведения — абзац (длинные абзацы режутся при импорте).
 */
class PlaybackService : Service(), TextToSpeech.OnInitListener, AudioManager.OnAudioFocusChangeListener {

    companion object {
        const val ACTION_OPEN = "audiobook.OPEN"
        const val ACTION_PLAY = "audiobook.PLAY"
        const val ACTION_PAUSE = "audiobook.PAUSE"
        const val ACTION_TOGGLE = "audiobook.TOGGLE"
        const val ACTION_NEXT = "audiobook.NEXT"
        const val ACTION_PREV = "audiobook.PREV"
        const val ACTION_NEXT_CHAPTER = "audiobook.NEXT_CHAPTER"
        const val ACTION_PREV_CHAPTER = "audiobook.PREV_CHAPTER"
        const val ACTION_SEEK = "audiobook.SEEK"
        const val ACTION_SPEED = "audiobook.SPEED"
        const val ACTION_STOP = "audiobook.STOP"
        const val EXTRA_BOOK_ID = "book_id"
        const val EXTRA_CHAPTER = "chapter"
        const val EXTRA_SPEED = "speed"

        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1

        fun send(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            val intent = Intent(context, PlaybackService::class.java).setAction(action)
            intent.configure()
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var storage: BookStorage
    private lateinit var tts: TextToSpeech
    private lateinit var session: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    private var ttsReady = false
    private var voiceOk = false
    private var wantPlay = false
    private var resumeOnFocus = false

    private var book: Book? = null
    private var chapterTitles: List<String> = emptyList()
    private var ch = 0
    private var par = 0
    private var playing = false
    private var speed = 1.0f
    private var error: String? = null

    private var utteranceCounter = 0L
    private var currentUtterance = ""
    private var focusRequest: AudioFocusRequest? = null

    private val audioAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            pause()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        storage = BookStorage(this)
        audioManager = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Воспроизведение", NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSessionCompat(this, "AudioBook").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSkipToNext() = nextParagraph()
                override fun onSkipToPrevious() = prevParagraph()
                override fun onStop() = stopAll()
            })
            isActive = true
        }
        tts = TextToSpeech(this, this)
        ContextCompat.registerReceiver(
            this, noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val i = intent ?: return START_NOT_STICKY
        when (i.action) {
            ACTION_OPEN -> i.getStringExtra(EXTRA_BOOK_ID)?.let { open(it) }
            ACTION_PLAY -> play()
            ACTION_PAUSE -> pause()
            ACTION_TOGGLE -> if (playing) pause() else play()
            ACTION_NEXT -> nextParagraph()
            ACTION_PREV -> prevParagraph()
            ACTION_NEXT_CHAPTER -> jump(ch + 1, 0)
            ACTION_PREV_CHAPTER -> jump(ch - 1, 0)
            ACTION_SEEK -> jump(i.getIntExtra(EXTRA_CHAPTER, 0), 0)
            ACTION_SPEED -> setSpeed(i.getFloatExtra(EXTRA_SPEED, 1f))
            ACTION_STOP -> stopAll()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(noisyReceiver) }
        tts.stop()
        tts.shutdown()
        session.release()
        abandonFocus()
        scope.cancel()
        PlayerBus.state.value = PlayerState()
        super.onDestroy()
    }

    // ---------- TTS ----------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            error = "Не удалось запустить синтез речи. Установите движок TTS (например, Speech Services by Google)."
            publish()
            return
        }
        ttsReady = true
        tts.setAudioAttributes(audioAttrs)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                scope.launch { if (utteranceId == currentUtterance && playing) advance() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                scope.launch {
                    if (utteranceId == currentUtterance) {
                        playing = false
                        error = "Ошибка синтеза речи"
                        publish()
                    }
                }
            }
        })
        applyLanguage()
        if (wantPlay) {
            wantPlay = false
            play()
        }
    }

    /** Выставляет язык книги и выбирает лучший голос, не требующий интернета. */
    private fun applyLanguage() {
        val b = book ?: return
        if (!ttsReady) return
        val locale = if (b.lang.isBlank()) Locale.getDefault()
        else Locale.forLanguageTag(b.lang.replace('_', '-'))

        val result = tts.setLanguage(locale)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            voiceOk = false
            error = "Нет голоса для языка «${locale.displayLanguage}». " +
                "Скачайте офлайн-голос в настройках синтеза речи."
            return
        }
        voiceOk = true
        error = null
        val voice = tts.voices.orEmpty()
            .filter {
                it.locale.language == locale.language &&
                    !it.isNetworkConnectionRequired &&
                    it.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
            }
            .maxByOrNull { it.quality }
        if (voice != null) tts.voice = voice
    }

    // ---------- Управление ----------

    private fun open(id: String) {
        if (book?.id == id) {
            publish()
            return
        }
        if (playing) pause()
        book = null
        PlayerBus.state.value = PlayerState(bookId = id)
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { storage.load(id) }
            if (loaded == null || loaded.chapters.isEmpty()) {
                error = "Не удалось открыть книгу"
                publish()
                return@launch
            }
            book = loaded
            chapterTitles = loaded.chapters.map { it.title }
            val (c, p) = storage.loadProgress(id)
            ch = c.coerceIn(0, loaded.chapters.lastIndex)
            par = p.coerceIn(0, loaded.chapters[ch].paragraphs.lastIndex)
            applyLanguage()
            publish()
            play()
        }
    }

    private fun play() {
        if (book == null || !ttsReady) {
            wantPlay = true
            return
        }
        if (!voiceOk) applyLanguage() // вдруг голос уже установили
        if (!voiceOk) {
            publish()
            return
        }
        error = null
        if (!requestFocus()) return
        playing = true
        speakCurrent()
        publish()
    }

    private fun pause(abandon: Boolean = true) {
        if (!playing) return
        playing = false
        currentUtterance = ""
        tts.stop()
        if (abandon) abandonFocus()
        storeProgress()
        publish()
    }

    private fun stopAll() {
        playing = false
        currentUtterance = ""
        tts.stop()
        abandonFocus()
        storeProgress()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun speakCurrent() {
        val b = book ?: return
        val text = b.chapters[ch].paragraphs[par]
        currentUtterance = "u${++utteranceCounter}"
        tts.setSpeechRate(speed)
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, currentUtterance)
        storeProgress()
    }

    private fun advance() {
        val b = book ?: return
        if (par + 1 < b.chapters[ch].paragraphs.size) {
            par++
        } else if (ch + 1 < b.chapters.size) {
            ch++
            par = 0
        } else {
            playing = false // книга закончилась
            abandonFocus()
            publish()
            return
        }
        speakCurrent()
        publish()
    }

    private fun jump(newCh: Int, newPar: Int) {
        val b = book ?: return
        ch = newCh.coerceIn(0, b.chapters.lastIndex)
        par = newPar.coerceIn(0, b.chapters[ch].paragraphs.lastIndex)
        if (playing) speakCurrent() else storeProgress()
        publish()
    }

    private fun nextParagraph() {
        val b = book ?: return
        if (par + 1 < b.chapters[ch].paragraphs.size) jump(ch, par + 1)
        else if (ch + 1 < b.chapters.size) jump(ch + 1, 0)
    }

    private fun prevParagraph() {
        val b = book ?: return
        if (par > 0) jump(ch, par - 1)
        else if (ch > 0) jump(ch - 1, b.chapters[ch - 1].paragraphs.lastIndex)
    }

    private fun setSpeed(s: Float) {
        speed = s.coerceIn(0.5f, 3f)
        if (playing) speakCurrent()
        publish()
    }

    private fun storeProgress() {
        book?.let { storage.saveProgress(it.id, ch, par) }
    }

    // ---------- Аудиофокус ----------

    private fun requestFocus(): Boolean {
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttrs)
            .setOnAudioFocusChangeListener(this)
            .build()
            .also { focusRequest = it }
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    }

    override fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (playing) {
                resumeOnFocus = true
                pause(abandon = false)
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) {
                resumeOnFocus = false
                play()
            }
        }
    }

    // ---------- Состояние, MediaSession, уведомление ----------

    private fun publish() {
        val b = book
        val chapter = b?.chapters?.getOrNull(ch)
        PlayerBus.state.value = PlayerState(
            bookId = b?.id,
            title = b?.title.orEmpty(),
            author = b?.author.orEmpty(),
            chapterTitles = chapterTitles,
            chapter = ch,
            paragraph = par,
            paragraphCount = chapter?.paragraphs?.size ?: 0,
            currentText = chapter?.paragraphs?.getOrNull(par).orEmpty(),
            playing = playing,
            speed = speed,
            error = error,
        )
        updateSession()
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun updateSession() {
        val b = book
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, b?.chapters?.getOrNull(ch)?.title ?: "")
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, b?.author ?: "")
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, b?.title ?: "")
                .build()
        )
        val state = if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP
                )
                .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, if (playing) speed else 0f)
                .build()
        )
    }

    private fun actionIntent(action: String): PendingIntent =
        PendingIntent.getForegroundService(
            this, action.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun buildNotification(): Notification {
        val b = book
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(b?.title ?: "Аудиокнига")
            .setContentText(b?.chapters?.getOrNull(ch)?.title ?: "")
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Назад", actionIntent(ACTION_PREV))
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Пауза" else "Играть",
                actionIntent(ACTION_TOGGLE),
            )
            .addAction(android.R.drawable.ic_media_next, "Вперёд", actionIntent(ACTION_NEXT))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun startForegroundCompat() {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
    }
}
