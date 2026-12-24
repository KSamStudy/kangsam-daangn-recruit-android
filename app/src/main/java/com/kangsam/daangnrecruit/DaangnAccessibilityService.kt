package com.kangsam.daangnrecruit

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.kangsam.daangnrecruit.reply.ContactFlow
import com.kangsam.daangnrecruit.reply.DaangnReply
import com.kangsam.daangnrecruit.reply.FirstMessageDryRun
import com.kangsam.daangnrecruit.reply.LiveGate
import com.kangsam.daangnrecruit.reply.LiveReply
import com.kangsam.daangnrecruit.reply.LiveTurn
import com.kangsam.daangnrecruit.sync.AccountSync
import com.kangsam.daangnrecruit.sync.DaangnSync
import com.kangsam.daangnrecruit.sync.DaangnWalker
import com.kangsam.daangnrecruit.sync.ScreenChatRoom
import com.kangsam.daangnrecruit.sync.ScreenDriver
import com.kangsam.daangnrecruit.sync.ScreenImport
import com.kangsam.daangnrecruit.sync.Snapshot
import com.kangsam.daangnrecruit.sync.StopGate
import com.kangsam.daangnrecruit.sync.SyncRunner
import com.kangsam.daangnrecruit.sync.UiNode
import com.kangsam.daangnrecruit.sync.UiTree
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 접근성 서비스 = '당근 가져오기'(프로세스 C, sync 폴더)의 손. 이 서비스는 화면을 읽고 누르는 일만 빌려주고,
 * 무엇을 읽고 언제 누를지는 sync 폴더의 코드가 정함.
 * - 사람이 당근 화면을 열면: 기능이 켜져 있을 때 그 화면을 읽어 앱에 맞춤 (공고 상세·지원자 목록·채팅방)
 * - 설정의 '당근에서 가져오기': SyncRunner가 이 손으로 당근을 돌며 가져옴 (도는 동안 화면 아래에 '가져오는 중' 띠, 화면 안 꺼짐)
 * - 지원자 상세의 '첫 메시지 드라이런': FirstMessageDryRun(reply 폴더)이 그 지원자 채팅방까지 가서 확인만 함 (입력·전송 없음)
 * - 지원자 탭의 '실제 발송 시험': LiveTurn(reply 폴더)이 테스트 폰 지원자 한 명의 채팅방에서 입력·전송까지 (언제 돌지는 LiveReply — 10/18)
 *   서비스가 켜질 때(폰·앱이 다시 켜짐 · 접근성을 다시 켬) 저장된 응대 할 일을 이어서 하게 하고(LiveReply.onServiceReady),
 *   화면이 켜지고 잠금이 풀리면 10초 뒤 기다리던 할 일을 이어서 하게 함 (onScreenOn — 10/20, 화면이 꺼져 있으면 당근을 못 다뤄서)
 * - 채팅방에서 지난 대화를 가져온 뒤: 연락처가 빈 지원자의 번호를 지난 대화에서 채움 (ContactFlow.fillFromHistory — 상태는 그대로)
 * 한 번에 하나만 돎 (driving)
 * 당근 앱 화면만 받음(packageNames). 폰 설정 → 접근성에서 켜야 동작.
 */
class DaangnAccessibilityService : AccessibilityService(), ScreenDriver {

    // DB 쓰기는 뒤에서, 가져오기 실행은 화면(메인) 차례로
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private val readLater = Runnable { readScreen() }
    private var lastSignature = ""
    private var lastReadAt = 0L
    private var banner: TextView? = null

    // 앱이 당근을 다룰 때 쓰는 손 — '전체 멈춤'이면 도는 중에도 읽기·누르기·쓰기를 막음
    private val hands = StopGate(this) { FeatureSettings.isOn(applicationContext, FeatureSettings.ALL_STOP) }

    /** 지금 앱이 당근을 다루는 중인지 (가져오기·드라이런·실제 발송 시험 — 한 번에 하나만, 그동안 사람이 연 화면 읽기는 쉼) */
    @Volatile
    var driving: Boolean = false
        private set

    // 화면이 켜지고 잠금이 풀림 → 잠깐 뒤 기다리던 응대 할 일을 이어서 (사람이 폰을 내려놓을 틈 — SCREEN_GRACE_MS)
    private val screenLater = Runnable { if (screenReady()) LiveReply.onScreenOn(applicationContext) }
    private var screenWatching = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!screenReady()) return
            handler.removeCallbacks(screenLater)
            handler.postDelayed(screenLater, SCREEN_GRACE_MS)
        }
    }

    override fun onServiceConnected() {
        instance = this
        Log.i(TAG, "접근성 서비스 연결됨")
        watchScreen()
        AppAlerts.clearAccessibilityNeeded(applicationContext)
        LiveReply.onServiceReady(applicationContext) // 폰·앱이 다시 켜졌거나 접근성을 다시 켬 → 저장된 할 일을 이어서
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        hideBanner()
        unwatchScreen()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        hideBanner()
        unwatchScreen()
        handler.removeCallbacks(readLater)
        handler.removeCallbacks(screenLater)
        ioScope.cancel()
        mainScope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    /** 앱이 당근을 다룰 수 있는 화면인지: 화면이 켜져 있고 잠금이 풀려 있음 (꺼져 있거나 잠겨 있으면 당근 화면이 안 그려져 누를 게 없음) */
    fun screenReady(): Boolean {
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }

    /** 화면 켜짐·잠금 풀림 알림을 받기 시작 (서비스가 켜져 있는 동안만) */
    private fun watchScreen() {
        if (screenWatching) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT) // 잠금이 풀림
            addAction(Intent.ACTION_SCREEN_ON)    // 화면이 켜짐 (잠금이 없으면 이것으로)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(screenReceiver, filter)
            screenWatching = true
        }.onFailure { saveError("화면 켜짐 알림 받기", it) }
    }

    private fun unwatchScreen() {
        if (!screenWatching) return
        screenWatching = false
        runCatching { unregisterReceiver(screenReceiver) }
    }

    // ---------- 사람이 연 화면 읽기

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() != DAANGN) return
        if (!DaangnSync.canRun(this) || driving) return
        // 화면이 바뀌는 동안 이벤트가 여러 번 오므로, 잠잠해지고 1초 뒤에 한 번만 읽음
        handler.removeCallbacks(readLater)
        handler.postDelayed(readLater, READ_DELAY_MS)
    }

    private fun readScreen() {
        if (!DaangnSync.canRun(this)) return // 기다리는 1초 사이에 '전체 멈춤'이 켜졌을 수 있음
        val screen = runCatching { current()?.let { ScreenImport.read(it.nodes) } }
            .onFailure { saveError("화면 읽기", it) }
            .getOrNull() ?: return
        // 같은 화면을 1분 안에 다시 읽은 거면 넘어감
        val now = System.currentTimeMillis()
        val signature = screen.toString()
        if (signature == lastSignature && now - lastReadAt < SAME_SCREEN_MS) return
        lastSignature = signature
        lastReadAt = now
        ioScope.launch {
            val db = DbOpen.db(applicationContext) ?: return@launch // DB를 못 열었으면 안 씀 (DbOpen)
            runCatching { ScreenImport.save(db, screen, ZoneId.systemDefault()) }
                .onSuccess { message ->
                    DaangnSync.saveLast(applicationContext, message)
                    Log.i(TAG, message)
                    if (screen is ScreenChatRoom) fillPhones()
                }
                .onFailure { saveError("화면에서 가져오기", it) }
        }
    }

    /** 화면에서 가져온 지난 대화로 연락처가 빈 지원자의 번호를 채움 (응대 B3 — 상태는 안 바꿈) */
    private suspend fun fillPhones() {
        val db = DbOpen.db(applicationContext) ?: return
        runCatching { ContactFlow.fillFromHistory(db) }
            .onSuccess { lines -> lines.forEach { Log.i(TAG, "지난 대화에서 번호: $it") } }
            .onFailure { saveError("지난 대화에서 번호 채우기", it) }
    }

    // ---------- '당근에서 가져오기' 버튼 (DaangnSync.start가 부름)

    fun runSync(onDone: (String, List<String>) -> Unit) {
        driving = true
        mainScope.launch {
            val db = DbOpen.db(applicationContext) ?: run {
                driving = false
                onDone(DB_CLOSED, emptyList())
                return@launch
            }
            showBanner(SYNC_BANNER)
            val runner = SyncRunner(hands, db, ZoneId.systemDefault(),
                say = { line ->
                    DaangnSync.say(line)
                    banner?.text = "$SYNC_BANNER\n$line"
                })
            val result = runCatching { runner.run() }.getOrElse { e ->
                saveError("당근에서 가져오기", e)
                openApp()
                "오류로 멈춤: ${e.message ?: e.javaClass.simpleName}"
            }
            hideBanner()
            driving = false
            onAlarm(db, runner.alarm)
            // 계정 맞추기: 닉네임이 다르면 '닉네임 다름'을 남겨 가져오기·사람이 연 화면 맞추기를 멈춤, 맞췄으면 풂
            when (val acc = runner.account) {
                is AccountSync.Result.Mismatch -> {
                    DaangnSync.setNicknameMismatch(applicationContext, acc.seen)
                    AppAlerts.nicknameMismatch(applicationContext, acc.seen) // 가져오기 멈춤 + 알림 (사용자 프로세스 C2)
                }
                is AccountSync.Result.Matched, is AccountSync.Result.Registered -> DaangnSync.setNicknameMismatch(applicationContext, null)
                else -> {}
            }
            onDone(result, runner.log)
            ioScope.launch { fillPhones() }
        }
    }

    // ---------- 지원자 상세의 '첫 메시지 드라이런' (DaangnReply.startDryRun이 부름)

    fun runDryRun(applicantId: Long, onDone: (String, List<String>) -> Unit) {
        driving = true
        mainScope.launch {
            val db = DbOpen.db(applicationContext) ?: run {
                driving = false
                onDone(DB_CLOSED, emptyList())
                return@launch
            }
            showBanner(DRY_BANNER)
            val runner = FirstMessageDryRun(hands, db, applicantId,
                say = { line ->
                    DaangnReply.say(line)
                    banner?.text = "$DRY_BANNER\n$line"
                })
            val result = runCatching { runner.run() }.getOrElse { e ->
                saveError("첫 메시지 드라이런", e)
                openApp()
                "드라이런 오류로 멈춤: ${e.message ?: e.javaClass.simpleName}"
            }
            hideBanner()
            driving = false
            onAlarm(db, runner.alarm)
            onDone(result, runner.log)
        }
    }

    // ---------- 지원자 탭의 '실제 발송 시험' (LiveReply가 부름 — 테스트 폰 지원자 한 명에게만, 10/18)

    fun runLiveTurn(applicantId: Long, config: LiveGate.Config, onDone: (String, List<String>, LiveTurn.Outcome) -> Unit) {
        driving = true
        mainScope.launch {
            val db = DbOpen.db(applicationContext) ?: run {
                driving = false
                onDone(DB_CLOSED, emptyList(), LiveTurn.Outcome.STOPPED)
                return@launch
            }
            val title = if (config.mode == LiveGate.Mode.LIVE) LIVE_BANNER else REHEARSAL_BANNER
            showBanner(title)
            val turn = LiveTurn(hands, db, config, applicantId,
                say = { line ->
                    LiveReply.say(line)
                    banner?.text = "$title\n$line"
                })
            var failed = false
            val result = runCatching { turn.run() }.getOrElse { e ->
                failed = true
                saveError("실제 발송 시험", e)
                openApp()
                "오류로 멈춤: ${e.message ?: e.javaClass.simpleName}"
            }
            hideBanner()
            driving = false
            onAlarm(db, turn.alarm)
            onDone(result, turn.log, if (failed) LiveTurn.Outcome.STOPPED else turn.outcome)
        }
    }

    /**
     * 가져오는 동안 화면 아래쪽에 띠를 띄움: 앱이 당근을 다루는 중임을 보여 주고, 도는 동안 화면이 꺼지지 않게 함 (FLAG_KEEP_SCREEN_ON).
     * 접근성 서비스만 띄울 수 있는 칸이라 다른 권한이 필요 없고, 손가락 터치는 그대로 아래로 지나감
     */
    private fun showBanner(title: String) {
        if (banner != null) return
        val view = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setBackgroundColor(0xDD333333.toInt())
            textSize = 13f
            setPadding(36, 20, 36, 20)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 320
        }
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).addView(view, params) }
            .onSuccess { banner = view }
            .onFailure { saveError("가져오기 띠", it) }
    }

    private fun hideBanner() {
        val view = banner ?: return
        banner = null
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view) }
    }

    // ---------- ScreenDriver: 가져오기가 쓰는 손

    override fun current(): Snapshot? {
        // 가져오는 동안에는 접근성 칸 기억(캐시)을 비우고 매번 새로 읽음: 화면이 한꺼번에 바뀔 때 '바뀜' 알림 일부가 빠지면
        // 옛 칸이 남아 새로 뜬 내용을 못 볼 수 있어서 (10/18 채팅 목록 의심 원인 중 하나). 안드로이드 13부터 됨
        if (driving && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) clearCache()
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != DAANGN) return null
        return snapshotOf(root)
    }

    override fun openDaangn(): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(DAANGN) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(intent) }.isSuccess
    }

    override fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        runCatching { startActivity(intent) }
    }

    override fun click(s: Snapshot, index: Int): Boolean = refs(s).getOrNull(index)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false

    /** 입력창에 글자 넣기 (실제 발송 시험만 씀 — 가져오기·드라이런은 안 씀). 빈 글자면 지움. 안 되면 입력창을 한 번 고른 뒤 다시 */
    override fun setText(s: Snapshot, index: Int, text: String): Boolean {
        val node = refs(s).getOrNull(index) ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * 화면 방향(위·아래)으로 스크롤. 채팅방처럼 거꾸로 쌓는 목록에서는 '앞·뒤' 동작의 방향이 반대라,
     * 위·아래 동작이 있는 칸이면 그것만 씀 (그 방향 동작이 없으면 끝까지 간 것). 위·아래 동작이 아예 없는 칸만 앞·뒤로
     */
    override fun scroll(s: Snapshot, index: Int, up: Boolean): Boolean {
        val node = refs(s).getOrNull(index) ?: return false
        val upAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        val downAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        val actions = node.actionList.map { it.id }
        val want = if (up) upAction else downAction
        if (want in actions) return node.performAction(want)
        if (upAction in actions || downAction in actions) return false
        return node.performAction(if (up) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    override fun back() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    override suspend fun pause(ms: Long) = delay(ms)

    override fun clock(): Long = SystemClock.uptimeMillis()

    /**
     * 개발용: 앱이 본 화면을 앱 전용 폴더(files/debug/이름.xml)에 uiautomator 덤프 모양으로 남김 (덮어씀).
     * 칸마다 누르기·스크롤 동작 목록(actions)도 적음. 맥으로 옮기기:
     * adb exec-out run-as com.kangsam.daangnrecruit cat files/debug/이름.xml > ~/Desktop/이름.xml
     */
    override fun saveScreen(s: Snapshot, name: String) {
        val refs = refs(s)
        val xml = UiTree.toXml(s.nodes) { i ->
            val actions = refs.getOrNull(i)?.actionList.orEmpty().mapNotNull { actionName(it.id) }
            if (actions.isEmpty()) emptyMap() else mapOf("actions" to actions.joinToString(" "))
        }
        ioScope.launch {
            runCatching {
                val dir = File(filesDir, "debug").apply { mkdirs() }
                File(dir, "$name.xml").writeText(xml)
            }.onFailure { saveError("화면 저장 (개발용)", it) }
        }
    }

    /** 개발용: 이름이 이 글자로 시작하는 저장 화면을 지움 (가져오기가 채팅 목록 화면을 한 장씩 남기기 전에 지난번 것을 지움) */
    override fun clearScreens(prefix: String) {
        runCatching {
            File(filesDir, "debug").listFiles { f -> f.name.startsWith(prefix) }?.forEach { it.delete() }
        }.onFailure { saveError("화면 저장 지우기 (개발용)", it) }
    }

    /** 화면 저장에 적을 동작 이름 (누르기·스크롤만) */
    private fun actionName(id: Int): String? = when (id) {
        AccessibilityNodeInfo.ACTION_CLICK -> "click"
        AccessibilityNodeInfo.ACTION_LONG_CLICK -> "longClick"
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> "forward"
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> "backward"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id -> "up"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id -> "down"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id -> "left"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id -> "right"
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private fun refs(s: Snapshot): List<AccessibilityNodeInfo> = s.handle as? List<AccessibilityNodeInfo> ?: emptyList()

    /** 접근성 칸 나무를 위에서부터 펼침 (부모 먼저) — uiautomator 덤프와 같은 차례 */
    private fun snapshotOf(root: AccessibilityNodeInfo): Snapshot {
        val nodes = ArrayList<UiNode>()
        val refs = ArrayList<AccessibilityNodeInfo>()
        val r = Rect()
        fun walk(n: AccessibilityNodeInfo, parent: Int, depth: Int) {
            if (depth > MAX_DEPTH || nodes.size > MAX_NODES) return
            n.getBoundsInScreen(r)
            val index = nodes.size
            nodes.add(
                UiNode(
                    parent = parent, depth = depth,
                    cls = n.className?.toString().orEmpty(),
                    text = n.text?.toString().orEmpty(),
                    desc = n.contentDescription?.toString().orEmpty(),
                    viewId = n.viewIdResourceName.orEmpty(),
                    clickable = n.isClickable, longClickable = n.isLongClickable,
                    scrollable = n.isScrollable, selected = n.isSelected,
                    left = r.left, top = r.top, right = r.right, bottom = r.bottom,
                )
            )
            refs.add(n)
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                walk(child, index, depth + 1)
            }
        }
        walk(root, -1, 0)
        return Snapshot(nodes, refs)
    }

    /**
     * 당근을 다루다 멈춤 글자(보안 인증·이용 제한 등)를 봤으면: 전체 멈춤 + 계정 상태 기록(경고·정지) + 앱 알림
     * (사용자 프로세스 '예외 처리', 점검 P1-7 — 전에는 실제 발송 시험만 끔). 다시 시작은 사람이 설정에서
     */
    private fun onAlarm(db: AppDatabase, stop: DaangnWalker.Stop?) {
        stop ?: return
        FeatureSettings.set(applicationContext, FeatureSettings.ALL_STOP, true)
        AppAlerts.allStop(applicationContext, stop.word, stop.notice)
        ioScope.launch {
            runCatching { Safety.record(db, Safety.currentAccount(db), stop.word, stop.notice, System.currentTimeMillis()) }
                .onSuccess { e -> Log.w(TAG, "전체 멈춤 — '${stop.word}'" + (e?.let { " · 계정 상태 기록 '${it.kind}'" } ?: " · 계정이 없어 기록 없음")) }
                .onFailure { saveError("계정 상태 기록", it) }
        }
    }

    private fun saveError(place: String, e: Throwable) {
        Log.e(TAG, "$place 오류", e)
        ioScope.launch {
            runCatching {
                DbOpen.db(applicationContext)?.errorLogDao()?.insert(
                    ErrorLog(time = System.currentTimeMillis(), place = place, message = e.message ?: e.javaClass.simpleName)
                )
            }
        }
    }

    companion object {
        private const val TAG = "DaangnScreen"
        private const val DAANGN = "com.towneers.www"
        private const val READ_DELAY_MS = 1_000L
        private const val SAME_SCREEN_MS = 60_000L
        private const val SCREEN_GRACE_MS = 10_000L // 잠금이 풀린 뒤 응대 할 일을 이어서 하기 전 기다리는 시간 (사람이 폰을 내려놓을 틈)
        private const val MAX_DEPTH = 100
        private const val MAX_NODES = 5_000
        private const val SYNC_BANNER = "당근 가져오는 중 — 폰을 만지지 마세요 (멈추려면 홈 버튼)"
        private const val DRY_BANNER = "첫 메시지 드라이런 중 (입력·전송 안 함) — 폰을 만지지 마세요 (멈추려면 홈 버튼)"
        private const val LIVE_BANNER = "실제 발송 시험 중 (테스트 폰 지원자에게만) — 폰을 만지지 마세요 (멈추려면 홈 버튼)"
        private const val REHEARSAL_BANNER = "발송 연습 중 (입력하고 지움 · 전송 안 함) — 폰을 만지지 마세요 (멈추려면 홈 버튼)"
        private const val DB_CLOSED = "안 돎 — 앱 기록(DB)을 못 열어 전체 멈춤 중이에요 (앱 첫 화면 안내)"

        /** 지금 켜져 있는 서비스 (꺼져 있으면 null) — '당근에서 가져오기' 버튼이 씀 */
        @Volatile
        var instance: DaangnAccessibilityService? = null
            private set
    }
}
