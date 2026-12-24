package com.kangsam.daangnrecruit.sync

/**
 * '전체 멈춤' 문지기: 멈춤이 켜져 있으면 당근 화면을 읽지도 누르지도 쓰지도 않음.
 * 시작할 때만 보던 것을 도는 중에도 손 한 번마다 봄. 우리 앱으로 돌아오기·기다리기는 그대로
 */
class StopGate(private val hand: ScreenDriver, private val stopped: () -> Boolean) : ScreenDriver by hand {
    override fun current(): Snapshot? = if (stopped()) null else hand.current()
    override fun openDaangn(): Boolean = !stopped() && hand.openDaangn()
    override fun click(s: Snapshot, index: Int): Boolean = !stopped() && hand.click(s, index)
    override fun scroll(s: Snapshot, index: Int, up: Boolean): Boolean = !stopped() && hand.scroll(s, index, up)
    override fun setText(s: Snapshot, index: Int, text: String): Boolean = !stopped() && hand.setText(s, index, text)
    override fun back() { if (!stopped()) hand.back() }
    // 'by' 위임은 인터페이스의 기본 구현도 hand 로 넘기므로 saveScreen·clearScreens 는 따로 안 적음
}
