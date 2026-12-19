package app.interpreter.bili

// 后台播放的状态与决策。保持纯逻辑（不依赖 Android 类型），便于 JVM 单元测试。
// 区分“视频实际状态”和“用户意图”：只有用户没有主动暂停、且离开前台时确实在播放，
// 才进入后台播放；后台被意外暂停时在有限次数/时间内尝试恢复。
data class BackgroundTick(
    val serviceWanted: Boolean,
    val playVideo: Boolean,
    val pauseVoice: Boolean,
)

class BackgroundSession {
    var foreground = true
        private set
    @Volatile var userPaused = false
        private set
    var keepPausedService = false
        private set
    var backgroundWanted = false
        private set
    var lastPlaying = false
        private set
    var recoveryAttempts = 0
        private set
    private var recoveryStartedAt = 0L
    private var lastRecoveryAt = 0L
    private var playingSince = 0L
    private var waitingForPlayUntil = 0L

    fun reset() {
        foreground = true
        userPaused = false
        keepPausedService = false
        backgroundWanted = false
        lastPlaying = false
        waitingForPlayUntil = 0L
        clearRecovery()
    }

    fun enterForeground() {
        foreground = true
        backgroundWanted = false
        keepPausedService = false
        clearRecovery()
    }

    // 离开前台：只有真正在播放且未被用户暂停时，才进入后台播放。
    fun leaveForeground(now: Long = 0L) {
        foreground = false
        clearRecovery()
        backgroundWanted = (lastPlaying || now < waitingForPlayUntil) && !userPaused
    }

    fun userPausedInApp() {
        waitingForPlayUntil = 0L
        userPaused = true
        keepPausedService = false
        backgroundWanted = false
        clearRecovery()
    }

    fun userPlayedInApp(now: Long = 0L) {
        // A swipe may reach onPause before the first WebView playback callback.
        waitingForPlayUntil = now + 2500L
        userPaused = false
        keepPausedService = false
        if (!foreground) backgroundWanted = true
        clearRecovery()
    }

    // 通知栏“暂停”：在后台时保留前台服务，这样通知里的“继续”还能恢复播放。
    fun notificationPaused() {
        waitingForPlayUntil = 0L
        userPaused = true
        keepPausedService = !foreground
        clearRecovery()
    }

    fun notificationResumed() {
        userPaused = false
        keepPausedService = false
        if (!foreground) backgroundWanted = true
        clearRecovery()
    }

    // 放弃后台会话：视频缺失、服务无法启动或播放错误无法恢复时调用。
    fun abandonBackground() {
        backgroundWanted = false
        keepPausedService = false
        clearRecovery()
    }

    fun tick(paused: Boolean, held: Boolean, ended: Boolean, voiceFinishing: Boolean,
             playError: String, now: Long): BackgroundTick {
        val playing = !paused && !ended
        if (foreground) {
            if (playing || ended || playError.isNotBlank()) waitingForPlayUntil = 0L
            lastPlaying = playing || (held && !ended && !userPaused)
            if (playing) {
                userPaused = false
                keepPausedService = false
            }
            clearRecovery()
            return BackgroundTick(playing || held || voiceFinishing || now < waitingForPlayUntil, false, false)
        }
        if (userPaused) return BackgroundTick(keepPausedService, false, true)
        if (!backgroundWanted) return BackgroundTick(false, false, true)
        if (ended) {
            if (voiceFinishing) return BackgroundTick(true, false, false)
            abandonBackground()
            return BackgroundTick(false, false, true)
        }
        if (held) {
            clearRecovery()
            return BackgroundTick(true, false, false)
        }
        if (!paused) {
            // 恢复播放后稳定播放一段时间才清空计数；反复 play 又被暂停不会无限重试。
            if (recoveryAttempts > 0) {
                if (playingSince == 0L) playingSince = now
                if (now - playingSince >= RECOVERY_SETTLE_MS) clearRecovery()
            }
            return BackgroundTick(true, false, false)
        }
        playingSince = 0L
        // 后台被意外暂停（例如播放器页面响应 visibilitychange 自行 pause）：
        // 在有限次数/时间内尝试重新 play()，被播放策略拒绝或反复失败则放弃。
        if (recoveryAttempts > 0 && fatalPlayError(playError)) {
            abandonBackground()
            return BackgroundTick(false, false, true)
        }
        if (recoveryAttempts == 0) recoveryStartedAt = now
        if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS || now - recoveryStartedAt > RECOVERY_WINDOW_MS) {
            abandonBackground()
            return BackgroundTick(false, false, true)
        }
        val attempt = recoveryAttempts == 0 || now - lastRecoveryAt >= RECOVERY_INTERVAL_MS
        if (attempt) {
            recoveryAttempts++
            lastRecoveryAt = now
        }
        return BackgroundTick(true, attempt, false)
    }

    private fun clearRecovery() {
        recoveryAttempts = 0
        recoveryStartedAt = 0L
        lastRecoveryAt = 0L
        playingSince = 0L
    }

    private fun fatalPlayError(error: String) =
        error == "NotAllowedError" || error == "SecurityError" || error == "NotSupportedError"

    companion object {
        const val MAX_RECOVERY_ATTEMPTS = 8
        const val RECOVERY_INTERVAL_MS = 350L
        const val RECOVERY_WINDOW_MS = 5000L
        const val RECOVERY_SETTLE_MS = 1000L
    }
}
