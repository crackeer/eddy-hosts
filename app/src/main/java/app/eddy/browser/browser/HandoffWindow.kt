package app.eddy.browser.browser

/**
 * Remembers the URL most recently given to another app for a short while.
 *
 * A page can ask for the same link twice (the tap and a script), and opening the app a second time is harmless
 * but loading the URL here as well is not: the two race, and on a vendor WebView that race ends in a failed
 * CHECK. Kept free of Android types so the window can be tested.
 */
class HandoffWindow(private val windowMs: Long) {
    private var url = ""
    private var at = 0L

    /** True when [url] was already handed over less than [windowMs] ago. */
    fun isRepeat(url: String, now: Long): Boolean = url == this.url && now - at < windowMs

    fun record(url: String, now: Long) {
        this.url = url
        at = now
    }
}
