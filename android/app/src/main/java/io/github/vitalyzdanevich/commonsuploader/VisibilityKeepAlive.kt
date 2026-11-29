package io.github.vitalyzdanevich.commonsuploader

/**
 * Pure state machine deciding when to suppress background window-visibility
 * changes on the WebView so uploads continue while the screen is off, and when
 * to flush the real visibility once uploads finish.
 */
class VisibilityKeepAlive {
	@Volatile
	var keepAliveInBackground: Boolean = false

	private var realVisibility: Int = VISIBLE

	/** Returns the visibility to forward to the superclass, or null to suppress. */
	fun onVisibilityChanged(visibility: Int): Int? {
		realVisibility = visibility
		return if (keepAliveInBackground && visibility != VISIBLE) null else visibility
	}

	/** Returns a deferred non-visible state to flush once background keep-alive ends. */
	fun visibilityToSyncOnIdle(): Int? {
		return if (!keepAliveInBackground && realVisibility != VISIBLE) realVisibility else null
	}

	companion object {
		const val VISIBLE = 0
	}
}
