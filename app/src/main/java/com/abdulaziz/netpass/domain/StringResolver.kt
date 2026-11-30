package com.abdulaziz.netpass.domain

import android.content.Context
import androidx.annotation.StringRes

interface StringResolver {
    fun get(@StringRes resId: Int, vararg formatArgs: Any): String
}

class AndroidStringResolver(context: Context) : StringResolver {
    private val appContext = context.applicationContext

    override fun get(@StringRes resId: Int, vararg formatArgs: Any): String {
        return if (formatArgs.isEmpty()) {
            appContext.getString(resId)
        } else {
            appContext.getString(resId, *formatArgs)
        }
    }
}
