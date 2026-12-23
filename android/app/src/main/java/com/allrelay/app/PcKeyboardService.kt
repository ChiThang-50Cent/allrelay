package com.allrelay.app

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.Log
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Keyboard without any view, which inserts the text typed on the PC.
 *
 * The daemon selects it when the user starts typing on the PC. The protocol must be consistent with PcKeyboard in the daemon.
 */
class PcKeyboardService : InputMethodService() {
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var daemon: IBinder? = null
    private var connectTime = 0L
    private val daemonDeath = IBinder.DeathRecipient { mainHandler.post { selectPreviousKeyboard() } }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TRANSACTION_EDIT) {
                return super.onTransact(code, data, reply, flags)
            }
            enforceDaemon()
            val deleteCount = data.readInt()
            val text = data.readString().orEmpty()
            val result = runOnMainThread { edit(deleteCount, text) } ?: RESULT_NO_EDITOR
            reply?.writeNoException()
            reply?.writeInt(result)
            return true
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // After a reboot or an update of the app, this keyboard may still be selected without any daemon
        mainHandler.postDelayed({ if (daemon == null) selectPreviousKeyboard() }, DAEMON_TIMEOUT_MS)
    }

    override fun onDestroy() {
        instance = null
        mainHandler.removeCallbacksAndMessages(null)
        daemon?.unlinkToDeath(daemonDeath, 0)
        daemon = null
        super.onDestroy()
    }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return false
    }

    override fun onEvaluateFullscreenMode() = false

    private fun connect(newDaemon: IBinder, previousImeId: String?): Bundle {
        if (previousImeId != null) {
            prefs.edit().putString(PREF_PREVIOUS_IME, previousImeId).apply()
        }
        daemon?.unlinkToDeath(daemonDeath, 0)
        daemon = newDaemon
        connectTime = SystemClock.uptimeMillis()
        try {
            newDaemon.linkToDeath(daemonDeath, 0)
        } catch (_: RemoteException) {
            selectPreviousKeyboard()
        }
        return Bundle().apply {
            putBinder(EXTRA_BINDER, binder)
            putString(EXTRA_PREVIOUS_IME, prefs.getString(PREF_PREVIOUS_IME, null))
        }
    }

    private fun edit(deleteCount: Int, text: String): Int {
        // The system may stop this service long after it selected another keyboard, meanwhile the text field ignores the calls below
        if (instance !== this || !isSelected()) {
            return RESULT_NOT_SELECTED
        }
        val connection = currentInputConnection
        if (!currentInputStarted || connection == null) {
            return RESULT_NO_EDITOR
        }
        if (currentInputEditorInfo.inputType == InputType.TYPE_NULL && (deleteCount > 0 || text.all { it.code < 0x80 })) {
            // Not a real text field (a terminal for example), it expects key events
            return RESULT_NO_EDITOR
        }
        if (SystemClock.uptimeMillis() - connectTime < SETTLE_TIMEOUT_MS && connection.getTextBeforeCursor(1, 0) == null) {
            // If this keyboard was just selected several times, the connection may be an old one, ignored by the text field. The daemon retries.
            // Some text fields never return anything, so do not wait forever.
            return RESULT_NO_EDITOR
        }
        connection.beginBatchEdit()
        if (deleteCount > 0) {
            connection.deleteSurroundingText(deleteCount, 0)
        }
        if (text.isNotEmpty()) {
            connection.commitText(text, 1)
        }
        connection.endBatchEdit()
        // The calls above are asynchronous: wait for them, since the daemon may inject a key just after
        connection.getTextBeforeCursor(1, 0)
        return RESULT_DONE
    }

    private fun isSelected(): Boolean {
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return ComponentName.unflattenFromString(selected.orEmpty()) == ComponentName(this, PcKeyboardService::class.java)
    }

    private fun selectPreviousKeyboard() {
        val previous = prefs.getString(PREF_PREVIOUS_IME, null)
        try {
            if (previous != null) {
                switchInputMethod(previous)
            } else {
                switchToNextInputMethod(false)
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Previous keyboard is not available", e)
            switchToNextInputMethod(false)
        }
    }

    /** Gives access to the keyboard to the daemon. */
    class Provider : ContentProvider() {
        override fun onCreate() = true

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            enforceDaemon()
            val daemon = extras?.getBinder(EXTRA_BINDER)
            if (method != METHOD_CONNECT || daemon == null) {
                return null
            }
            // The system starts the service asynchronously. If it does not, the daemon selects the keyboard again.
            val deadline = SystemClock.uptimeMillis() + SERVICE_TIMEOUT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                val result = runOnMainThread { instance?.connect(daemon, arg) }
                if (result != null) {
                    return result
                }
                SystemClock.sleep(20)
            }
            return null
        }

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    companion object {
        private const val TAG = "AllRelay"
        private const val PREFS_NAME = "allrelay_keyboard"
        private const val PREF_PREVIOUS_IME = "previous_ime"
        private const val METHOD_CONNECT = "connect"
        private const val EXTRA_BINDER = "binder"
        private const val EXTRA_PREVIOUS_IME = "previousIme"
        private const val TRANSACTION_EDIT = IBinder.FIRST_CALL_TRANSACTION
        private const val RESULT_NO_EDITOR = 0
        private const val RESULT_DONE = 1
        private const val RESULT_NOT_SELECTED = 2
        private const val SERVICE_TIMEOUT_MS = 500L
        private const val DAEMON_TIMEOUT_MS = 5_000L
        // Shorter than EDITOR_TIMEOUT_MS in the daemon
        private const val SETTLE_TIMEOUT_MS = 800L
        private const val MAIN_THREAD_TIMEOUT_MS = 3_000L

        // Only accessed from the main thread
        private var instance: PcKeyboardService? = null

        private fun enforceDaemon() {
            val uid = Binder.getCallingUid()
            if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) {
                throw SecurityException("Only the AllRelay daemon may type text")
            }
        }

        private fun <T> runOnMainThread(block: () -> T): T? {
            val task = FutureTask(block)
            Handler(Looper.getMainLooper()).post(task)
            return try {
                task.get(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: ExecutionException) {
                Log.e(TAG, "PC keyboard error", e)
                null
            } catch (_: TimeoutException) {
                task.cancel(false)
                null
            }
        }
    }
}
