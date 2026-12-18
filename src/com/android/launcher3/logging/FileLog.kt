/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.launcher3.logging

import android.util.Log
import java.io.File
import java.io.PrintWriter

/** Logcat-only compatibility facade. Persistent file logging is disabled. */
object FileLog {
    const val ENABLED: Boolean = false
    const val LOG_DAYS: Int = 4

    @JvmStatic fun setDir(logsDir: File) = Unit
    @JvmStatic fun d(tag: String?, msg: String?, e: Exception?) { Log.d(tag, msg, e) }
    @JvmStatic fun d(tag: String?, msg: String) { Log.d(tag, msg) }
    @JvmStatic fun i(tag: String?, msg: String?, e: Exception?) { Log.i(tag, msg, e) }
    @JvmStatic fun i(tag: String?, msg: String) { Log.i(tag, msg) }
    @JvmStatic fun w(tag: String?, msg: String?, e: Exception?) { Log.w(tag, msg, e) }
    @JvmStatic fun w(tag: String?, msg: String) { Log.w(tag, msg) }
    @JvmStatic fun e(tag: String?, msg: String?, e: Exception?) { Log.e(tag, msg, e) }
    @JvmStatic fun e(tag: String, msg: String?) { Log.e(tag, msg, null) }
    @JvmOverloads @JvmStatic fun print(tag: String?, msg: String?, e: Exception? = null) = Unit
    @Throws(InterruptedException::class) @JvmStatic fun flushAll(out: PrintWriter?): Boolean = false
}
