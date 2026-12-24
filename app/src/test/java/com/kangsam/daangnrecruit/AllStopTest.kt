package com.kangsam.daangnrecruit

import com.kangsam.daangnrecruit.reply.LiveGate
import com.kangsam.daangnrecruit.reply.TaskRunner
import com.kangsam.daangnrecruit.sync.DaangnWalker
import com.kangsam.daangnrecruit.sync.ScreenDriver
import com.kangsam.daangnrecruit.sync.Snapshot
import com.kangsam.daangnrecruit.sync.StopGate
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 중지 깃발('전체 멈춤')이 켜지면 읽기·답장이 멈춤 + 폰 밖으로 나가는 길이 없음. 시험 작업 폴더 = app */
class AllStopTest {
    private class Hand : ScreenDriver {
        val calls = mutableListOf<String>()
        private var time = 0L
        override fun current(): Snapshot? { calls += "read"; return Snapshot(emptyList()) }
        override fun openDaangn(): Boolean { calls += "open"; return true }
        override fun openApp() { calls += "app" }
        override fun click(s: Snapshot, index: Int): Boolean { calls += "click"; return true }
        override fun scroll(s: Snapshot, index: Int, up: Boolean): Boolean { calls += "scroll"; return true }
        override fun setText(s: Snapshot, index: Int, text: String): Boolean { calls += "text"; return true }
        override fun back() { calls += "back" }
        override suspend fun pause(ms: Long) { time += ms }
        override fun clock(): Long = time
    }

    @Test fun stoppedMeansNoReadingOfDaangn() {
        val hand = Hand()
        val walker = DaangnWalker(StopGate(hand) { true }, {})
        assertThrows(DaangnWalker.Stop::class.java) { runBlocking { walker.open() } }
        assertThrows(DaangnWalker.Stop::class.java) { runBlocking { walker.waitFor { true } } }
        assertEquals(emptyList<String>(), hand.calls)
    }

    @Test fun stoppedMeansNoReplyTurnStarts() {
        val runner = TaskRunner(object : TaskRunner.Env {
            override suspend fun db(): AppDatabase? = error("멈춤인데 DB를 엶")
            override fun config() = LiveGate.Config(LiveGate.Mode.LIVE, "시험", 0L, daangnReply = true, allStop = true)
            override fun host(): TaskRunner.Host? = error("멈춤인데 당근 손을 부름")
            override fun now() = 0L
            override val zone: ZoneId get() = ZoneId.of("Asia/Seoul")
            override fun rehearsed() = emptySet<Long>()
            override fun addRehearsed(applicantId: Long) = Unit
            override fun saveResult(line: String, log: List<String>) = Unit
            override fun say(line: String) = Unit
            override fun screenNeeded() = Unit
            override fun clearScreenNeeded() = Unit
            override fun accessibilityNeeded() = Unit
            override fun staffCheck(applicantId: Long, name: String, reason: String) = Unit
            override suspend fun turnOff(before: LiveGate.Config, why: String) = Unit
        })
        assertNull(runBlocking { runner.runDue() })
    }

    @Test fun stopDuringARunBlocksTypingAndSending() {
        val hand = Hand()
        var stop = false
        val gate = StopGate(hand) { stop }
        val screen = gate.current()!!
        assertTrue(gate.setText(screen, 0, "a"))
        stop = true
        hand.calls.clear()
        assertNull(gate.current())
        assertFalse(gate.openDaangn())
        assertFalse(gate.setText(screen, 0, "b"))
        assertFalse(gate.click(screen, 0))
        assertFalse(gate.scroll(screen, 0, true))
        gate.back()
        assertEquals(emptyList<String>(), hand.calls)
        gate.openApp() // 우리 앱으로 돌아오기는 됨
        assertEquals(listOf("app"), hand.calls)
    }

    @Test fun phoneSidePathsCheckTheStopFlag() {
        fun source(name: String) = File("src/main/java/com/kangsam/daangnrecruit/$name").readText()
        assertTrue(source("DaangnNotificationListener.kt").contains("if (FeatureSettings.isOn(this, FeatureSettings.ALL_STOP)) return"))
        val service = source("DaangnAccessibilityService.kt")
        for (runner in listOf("SyncRunner(hands", "FirstMessageDryRun(hands", "LiveTurn(hands")) assertTrue(runner, service.contains(runner))
    }

    @Test fun appHasNoWayToSendDataOffThePhone() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("android.permission.INTERNET"))
        assertFalse(manifest.contains("android.permission.SEND_SMS"))
        val network = Regex("""java\.net\.|okhttp|retrofit|ktor|HttpURLConnection|SmsManager|DownloadManager|Intent\.ACTION_SEND""")
        val hits = File("src/main/java").walk().filter { it.isFile && it.extension == "kt" && network.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(emptyList<String>(), hits)
    }
}
