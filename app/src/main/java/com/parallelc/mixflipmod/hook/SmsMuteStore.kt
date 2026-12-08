package com.parallelc.mixflipmod.hook

import android.content.Context
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.Locale

internal object SmsMuteStore {
    private const val FILE = "mixflipmod_sms_mute"
    private const val SENDERS = "senders"
    private val number = Regex("\\+?[\\p{Nd} ().\\-]+")
    private val senderId = Regex("[A-Za-z0-9][A-Za-z0-9 ._\\-]*")

    fun countryIso(context: Context): String {
        val simCountry = context.getSystemService(TelephonyManager::class.java)?.simCountryIso
        return (simCountry?.takeIf { it.isNotBlank() } ?: Locale.getDefault().country).uppercase(Locale.ROOT)
    }

    fun key(address: String?, countryIso: String): String? {
        val sender = address?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!number.matches(sender)) return sender.takeIf(senderId::matches)
        val digits = PhoneNumberUtils.normalizeNumber(sender).takeIf { it.isNotEmpty() } ?: return null
        return PhoneNumberUtils.formatNumberToE164(digits, countryIso) ?: digits
    }

    fun mutedSenders(context: Context): Set<String> = preferences(context).getStringSet(SENDERS, null).orEmpty()

    fun toggle(context: Context, sender: String): Boolean {
        val senders = mutedSenders(context).toMutableSet()
        val muted = !senders.remove(sender)
        if (muted) senders.add(sender)
        preferences(context).edit().putStringSet(SENDERS, senders).apply()
        return muted
    }

    private fun preferences(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
