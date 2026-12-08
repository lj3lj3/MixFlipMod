package com.parallelc.mixflipmod.hook

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.database.Cursor
import android.database.CursorWrapper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Message
import android.provider.Telephony
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.ArrayMap
import android.util.LongSparseArray
import android.view.Menu
import android.view.View
import android.widget.TextView
import com.parallelc.mixflipmod.BuildConfig
import com.parallelc.mixflipmod.Prefs
import com.parallelc.mixflipmod.R
import com.parallelc.mixflipmod.hook.util.after
import com.parallelc.mixflipmod.hook.util.callMethod
import com.parallelc.mixflipmod.hook.util.field
import com.parallelc.mixflipmod.hook.util.findClass
import com.parallelc.mixflipmod.hook.util.hook
import com.parallelc.mixflipmod.hook.util.hookScope
import com.parallelc.mixflipmod.hook.util.log
import com.parallelc.mixflipmod.hook.util.logInfo
import com.parallelc.mixflipmod.hook.util.method
import com.parallelc.mixflipmod.module
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.roundToInt

internal object SmsMuteHook : BaseHook() {
    private const val PACKAGE = "com.android.mms"
    override val targetPackages = listOf(PACKAGE)
    private const val MUTE_MENU_ITEM = 0x4d4d5301
    private const val MUTE_PREF_TAG = "[$PACKAGE] SMS mute"
    private val booleanType = Boolean::class.javaPrimitiveType!!
    private val longType = Long::class.javaPrimitiveType!!

    override fun setupHooks(prefKey: String, param: PackageReadyParam) {
        if (prefKey != Prefs.SMS_MUTE_ENABLED) return
        // 这些混淆后的成员来自小米短信 18.0.0.48。
        val loader = param.classLoader
        val contact = loader.findClass("x3.a")
        val conversation = loader.findClass("x3.h")
        val address = contact.field("c")
        val recipients = conversation.field("c")
        installNotificationHooks(loader, address, recipients)
        val title = loader.findClass("u4.i6")
        val ui = ConversationUi(loader, title, address, recipients)
        ui.install()
        logInfo("$MUTE_PREF_TAG hooks installed")
    }

    private fun installNotificationHooks(loader: ClassLoader, address: Field, recipients: Field) {
        val notifications = loader.findClass("com.android.mms.transaction.m")
        val sqlite = loader.findClass("g5.k2")
        val notificationInfo = notifications.method(
            "q", Context::class.java, String::class.java, LongSparseArray::class.java,
            booleanType, ArrayMap::class.java, String::class.java,
        )
        val query = sqlite.method(
            "e", Context::class.java, ContentResolver::class.java, Uri::class.java,
            Array<String>::class.java, String::class.java, Array<String>::class.java, String::class.java,
        )
        val smsInfo = loader.findClass("com.miui.smsextra.sdk.SmsInfo")
        val extra = loader.findClass("com.miui.smsextra.sdk.ItemExtra")
        val smsArray = java.lang.reflect.Array.newInstance(smsInfo, 0).javaClass
        val freshSms = notifications.method("e", longType, booleanType, String::class.java, smsArray)
        val expressSms = notifications.method("w", Context::class.java, longType, extra, String::class.java)
        val receiver = loader.findClass("com.android.mms.transaction.SmsReceiverService\$f")
            .method("handleMessage", Message::class.java)
        val addressOfSms = smsInfo.method("getAddress")
        val bodyOfSms = smsInfo.method("getBody")
        val msgIdOfSms = smsInfo.method("getMsgId")
        val nativeUi = loader.findClass("com.android.mms.ui.r1")
        val otp = nativeUi.method("U", Context::class.java, String::class.java, String::class.java)
        val otpCache = loader.findClass("com.android.mms.transaction.m\$j").field("b")
        val otpInExtra = extra.method("getOTP")
        val smsApp = loader.findClass("com.android.mms.MmsApp").method("b")
        val contactForAddress = address.declaringClass.method("i", String::class.java)
        val conversationForThread = recipients.declaringClass.method("k", longType, booleanType)
        val voiceReport = nativeUi.method(
            "X", Context::class.java, address.declaringClass, String::class.java, String::class.java,
            Int::class.javaPrimitiveType!!,
        )

        fun isOtp(context: Context, sender: String, body: String?, id: String? = null): Boolean = runCatching {
            if (id != null) {
                val cached = (otpCache.get(null) as Map<*, *>)[id]
                if (extra.isInstance(cached) && !(otpInExtra.invoke(cached) as? String).isNullOrEmpty()) return@runCatching true
            }
            !body.isNullOrEmpty() && otp.invoke(null, context, sender, body) == true
        }.getOrElse {
            log("$MUTE_PREF_TAG verification code classification failed", it)
            true
        }

        val ordinaryQuery = hookScope(query) { chain ->
            val result = chain.proceed()
            if (chain.args[2] != Telephony.Sms.CONTENT_URI || result !is Cursor) return@hookScope result
            val context = chain.args[0] as Context
            val muted = SmsMuteStore.mutedSenders(context)
            if (muted.isEmpty()) return@hookScope result
            val senderColumn = result.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyColumn = result.getColumnIndex(Telephony.Sms.BODY)
            val idColumn = result.getColumnIndex(Telephony.Sms._ID)
            if (senderColumn < 0 || bodyColumn < 0 || idColumn < 0) return@hookScope result
            val country = SmsMuteStore.countryIso(context)
            // 会话聚合只会从头顺序读这个游标。先过滤，再计算标题、内容和未读会话数。
            NotificationCursor(result) {
                val sender = result.getString(senderColumn)
                sender == null || SmsMuteStore.key(sender, country) !in muted ||
                    isOtp(context, sender, result.getString(bodyColumn), result.getString(idColumn))
            }
        }
        hook(notificationInfo) { chain ->
            // true 是原生验证码查询，保留它的通知与防打扰规则。
            if (chain.args[3] == true) chain.proceed() else ordinaryQuery.run { chain.proceed() }
        }

        val newSmsScope = hookScope(freshSms) { chain ->
            val message = (chain.args[3] as Array<*>).singleOrNull() ?: return@hookScope chain.proceed()
            val context = smsApp.invoke(null) as? Context ?: return@hookScope chain.proceed()
            val sender = addressOfSms.invoke(message) as? String ?: return@hookScope chain.proceed()
            if (!isMuted(context, sender)) return@hookScope chain.proceed()
            val body = bodyOfSms.invoke(message) as? String
            val messageId = msgIdOfSms.invoke(message)?.toString()
            if (isOtp(context, sender, body, messageId)) return@hookScope chain.proceed()
            // 原生的免打扰分支也返回联系人。此处跳过通知刷新，避免旧验证码因新普通短信再次响铃。
            contactForAddress.invoke(null, sender)
        }
        val expressScope = hookScope(expressSms) { chain ->
            val context = chain.args[0] as Context
            if (SmsMuteStore.mutedSenders(context).isEmpty() || !(otpInExtra.invoke(chain.args[2]) as? String).isNullOrEmpty()) {
                return@hookScope chain.proceed()
            }
            val conversation = conversationForThread.invoke(null, chain.args[1], true)
            val contact = (conversation?.let(recipients::get) as? List<*>)?.singleOrNull()
            val sender = contact?.let(address::get) as? String
            if (sender != null && isMuted(context, sender)) contact else chain.proceed()
        }
        val voiceScope = hookScope(voiceReport) { chain ->
            val context = chain.args[0] as Context
            val sender = chain.args[2] as? String ?: return@hookScope chain.proceed()
            if (isMuted(context, sender) && !isOtp(context, sender, chain.args[3] as? String)) null
            else chain.proceed()
        }
        hook(receiver) { chain ->
            val intent = (chain.args[0] as Message).obj as? Intent
            if (intent?.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return@hook chain.proceed()
            newSmsScope.run { expressScope.run { voiceScope.run { chain.proceed() } } }
        }
    }

    private fun isMuted(context: Context, address: String): Boolean {
        val muted = SmsMuteStore.mutedSenders(context)
        return muted.isNotEmpty() && SmsMuteStore.key(address, SmsMuteStore.countryIso(context)) in muted
    }

    private class NotificationCursor(cursor: Cursor, private val include: () -> Boolean) : CursorWrapper(cursor) {
        override fun moveToFirst() = includeFrom(super.moveToFirst())
        override fun moveToNext() = includeFrom(super.moveToNext())

        private fun includeFrom(onRow: Boolean): Boolean {
            if (!onRow) return false
            do {
                if (include()) return true
            } while (super.moveToNext())
            return false
        }
    }

    private class MuteIconSpan(private val icon: Drawable) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int =
            paint.textSize.roundToInt()

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int,
            y: Int, bottom: Int, paint: Paint,
        ) {
            val size = (paint.textSize * 0.8f).roundToInt()
            val left = x.roundToInt()
            val iconTop = (y + (paint.ascent() + paint.descent() - size) / 2f).roundToInt()
            icon.setBounds(left, iconTop, left + size, iconTop + size)
            icon.setTint(paint.color)
            icon.draw(canvas)
        }
    }

    private class ConversationUi(
        private val loader: ClassLoader,
        private val title: Class<*>,
        private val address: Field,
        private val recipients: Field,
    ) {
        private val titleContext = title.field("a")
        private val titleContact = title.field("b")
        private val redrawTitle = title.method("f")
        private val row = loader.findClass("com.android.mms.ui.ConversationListItem")
        private val rowTitle = row.field("b")
        private val specialRow = row.field("B")
        private val rowType = row.field("C")
        private val rowConversation = row.field("z")
        private val rowTitles = WeakHashMap<TextView, RowTitle>()
        private val titleIconContext = ThreadLocal<Context>()
        private var resources: Resources? = null

        private data class RowTitle(val sender: String, val text: CharSequence, val description: CharSequence?)

        fun install() {
            val single = loader.findClass("com.android.mms.ui.u2")
            val legacy = loader.findClass("com.android.mms.ui.SingleRecipientConversationActivityDeprecated")
            val titleSetter = loader.findClass("miuix.appcompat.internal.app.widget.t").method("w", CharSequence::class.java)
            val renderTitle = title.method("e", String::class.java, String::class.java)
            module!!.deoptimize(loader.findClass("miuix.appcompat.app.q0").method(
                "onPreparePanel", Int::class.javaPrimitiveType!!, View::class.java, Menu::class.java,
            ))
            hook(titleSetter) { chain ->
                val context = titleIconContext.get() ?: return@hook chain.proceed()
                val original = chain.args[0] as? CharSequence ?: return@hook chain.proceed()
                chain.proceed(arrayOf(titleWithMuteIcon(context, original)))
            }
            hook(renderTitle) { chain ->
                val helper = chain.thisObject ?: return@hook chain.proceed()
                val context = titleContext.get(helper) as Context
                val sender = titleContact.get(helper)?.let(address::get) as? String
                if (sender == null || !isMuted(context, sender)) return@hook chain.proceed()
                titleIconContext.set(context)
                try {
                    chain.proceed()
                } finally {
                    titleIconContext.remove()
                }
            }
            installList()
            installMenu(single, single.method("r1"), single.field("Q3"))
            installMenu(legacy, legacy.method("u0"), legacy.field("i2"))
        }

        private fun installList() {
            val holder = loader.findClass("androidx.recyclerview.widget.RecyclerView\$e0")
            val bugleRow = loader.findClass("b5.d1")
            val bugleTitle = bugleRow.field("G")
            val bindBugleTitle = bugleRow.method("C", recipients.declaringClass, booleanType)
            hook(bindBugleTitle, after { chain, result ->
                bindRowTitle(bugleTitle.get(chain.thisObject) as TextView, chain.args[0])
                result
            })

            val holderView = holder.field("a")
            val bind = loader.findClass("u4.e1").method("F", holder, Cursor::class.java, Int::class.javaPrimitiveType!!)
            val callback = loader.findClass("com.android.mms.ui.ConversationListItem\$c")
            val callbackView = callback.declaredFields.single { it.type == row }.also { it.isAccessible = true }
            hook(bind, after { chain, result ->
                val item = holderView.get(chain.args[0])
                if (row.isInstance(item)) bindLegacyRow(item as View)
                result
            })
            hook(callback.method("run"), after { chain, result ->
                val item = callbackView.get(chain.thisObject) as View
                bindLegacyRow(item)
                result
            })
        }

        private fun bindLegacyRow(item: View) {
            val label = rowTitle.get(item) as TextView
            if (specialRow.getBoolean(item) || rowType.getInt(item) != 0) rowTitles.remove(label)
            else bindRowTitle(label, rowConversation.get(item))
        }

        private fun bindRowTitle(view: TextView, conversation: Any?) {
            val address = singleAddress(conversation?.let(recipients::get))
            val sender = SmsMuteStore.key(address, SmsMuteStore.countryIso(view.context))
            if (sender == null) {
                rowTitles.remove(view)
                return
            }
            val original = RowTitle(sender, view.text, view.contentDescription)
            rowTitles[view] = original
            if (sender in SmsMuteStore.mutedSenders(view.context)) updateRowTitle(view, original, true)
        }

        private fun updateRowTitle(view: TextView, original: RowTitle, muted: Boolean) {
            view.text = if (muted) titleWithMuteIcon(view.context, original.text) else original.text
            view.contentDescription = if (muted) moduleResources(view.context).getString(
                R.string.sms_muted_title, original.description ?: original.text,
            )
            else original.description
        }

        private fun installMenu(host: Class<*>, getRecipients: Method, titleHelper: Field) {
            val prepareMenu = host.method("onPrepareOptionsMenu", Menu::class.java)
            hook(prepareMenu, after { chain, result ->
                val owner = chain.thisObject ?: return@after result
                val activity = (owner as? Activity ?: owner.callMethod("getActivity")) as? Activity
                    ?: return@after result
                val sender = singleAddress(getRecipients.invoke(owner)) ?: return@after result
                val key = SmsMuteStore.key(sender, SmsMuteStore.countryIso(activity)) ?: return@after result
                val menu = chain.args[0] as Menu
                val group = activity.resources.getIdentifier("miuix_action_end_menu_group", "id", PACKAGE)
                val label = actionTitle(activity, key in SmsMuteStore.mutedSenders(activity))
                val item = menu.add(group, MUTE_MENU_ITEM, 1, label)
                item.setOnMenuItemClickListener {
                    val currentAddress = singleAddress(getRecipients.invoke(owner))
                    if (SmsMuteStore.key(currentAddress, SmsMuteStore.countryIso(activity)) == key) {
                        val muted = SmsMuteStore.toggle(activity, key)
                        logInfo("$MUTE_PREF_TAG ${if (muted) "enabled" else "disabled"} for a sender")
                        item.title = actionTitle(activity, muted)
                        titleHelper.get(owner)?.let { redrawTitle.invoke(it) }
                        rowTitles.forEach { (view, original) ->
                            if (original.sender == key) updateRowTitle(view, original, muted)
                        }
                    }
                    true
                }
                result
            })
            hook(host.method("onResume"), after { chain, result ->
                val owner = chain.thisObject ?: return@after result
                if (singleAddress(getRecipients.invoke(owner)) != null) {
                    owner.callMethod("setImmersionMenuEnabled", true)
                }
                result
            })
        }

        private fun singleAddress(contacts: Any?): String? =
            (contacts as? List<*>)?.singleOrNull()?.let(address::get) as? String

        private fun actionTitle(context: Context, muted: Boolean): String = moduleResources(context).getString(
            if (muted) R.string.sms_unmute_notifications else R.string.sms_mute_notifications,
        )

        private fun titleWithMuteIcon(context: Context, title: CharSequence): CharSequence {
            val resources = moduleResources(context)
            val icon = MuteIconSpan(resources.getDrawable(R.drawable.ic_sms_muted, null).mutate())
            icon.contentDescription = resources.getString(R.string.sms_muted_description)
            return SpannableStringBuilder("\uFFFC").append(title).apply {
                setSpan(icon, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        private fun moduleResources(context: Context): Resources = resources
            ?: context.createPackageContext(BuildConfig.APPLICATION_ID, 0).resources.also { resources = it }
    }
}
