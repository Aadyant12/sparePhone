package dev.deskhand

import android.app.Application
import dev.deskhand.core.Log
import dev.deskhand.service.DeskhandService

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Log.sink = object : Log.Sink {
            override fun log(level: Char, msg: String, t: Throwable?) {
                when (level) {
                    'D' -> android.util.Log.d(TAG, msg, t)
                    'I' -> android.util.Log.i(TAG, msg, t)
                    'W' -> android.util.Log.w(TAG, msg, t)
                    else -> android.util.Log.e(TAG, msg, t)
                }
            }
        }
        // Opening the app (or the accessibility service binding) is enough to bring the service up.
        DeskhandService.start(this)
    }

    companion object {
        const val TAG = "Deskhand"
    }
}
