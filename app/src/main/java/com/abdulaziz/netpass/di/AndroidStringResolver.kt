package com.abdulaziz.netpass.di

import android.content.Context
import androidx.annotation.StringRes
import com.abdulaziz.netpass.domain.StringResolver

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
