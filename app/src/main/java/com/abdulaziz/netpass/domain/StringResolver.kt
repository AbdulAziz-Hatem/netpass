package com.abdulaziz.netpass.domain

import androidx.annotation.StringRes

interface StringResolver {
    fun get(@StringRes resId: Int, vararg formatArgs: Any): String
}
