package com.Johnny.wcx.features.items.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.Johnny.wcx.constants.PackageNames
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.core.models.IWeContact
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.ContactsSelector
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.thread

/**
 * 好友朋友圈通知
 *
 * 与「自定义通知铃声」的对话规则采用同一套交互：一次勾选多个个人/群，保存后这些好友发朋友圈
 * 就会收到系统通知。监听 SnsInfo 数据库插入/更新即可拿到作者与文案（无需反混淆朋友圈 protobuf）；
 * 通知正文中的文案来自 [WeMomentsApi.getContentText]，没有文字时明确提示。
 *
 * 每条通知都带「我知道了」按钮：点按钮（或直接点通知）即视为用户确认已知晓，通知会被取消。
 */
@Feature(
    name = "朋友圈通知",
    categories = ["通知"],
    description = "勾选好友后，他们发布朋友圈时立即通知你；有文字内容时一并显示文案\n• 可一次选择多个个人/群\n• 通知上的「我知道了」用于确认已知晓该条通知\n• 图片/视频等无文字动态会明确标注"
)
object MomentsNotification : ClickableFeature(),
    WeDatabaseListenerApi.IInsertListener,
    WeDatabaseListenerApi.IUpdateListener {

    private const val TAG = "MomentsNotification"

    private const val PREFS_TARGETS = "moments_notification_targets_v1"
    private const val PREFS_NOTIFIED = "moments_notification_notified_ids_v1"
    private const val MAX_NOTIFIED = 500

    private const val CHANNEL_ID = "wekit_moments_notify"
    private const val NOTIFY_TAG = "wekit_moments_"

    private const val ACTION_CONFIRM = "com.Johnny.wcx.action.MOMENTS_NOTIFY_CONFIRM"
    private const val EXTRA_WXID = "extra_wxid"
    private const val EXTRA_SNS_ID = "extra_sns_id"

    override val alwaysEnabled = true
    override val noSwitchWidget = true

    @Serializable
    data class WatchedTarget(val wxId: String, val name: String) : java.io.Serializable

    private val json = Json { ignoreUnknownKeys = true }

    var targets: List<WatchedTarget>
        get() {
            val raw = WePrefs.getString(PREFS_TARGETS).orEmpty()
            if (raw.isBlank()) return emptyList()
            return runCatching { json.decodeFromString<List<WatchedTarget>>(raw) }
                .onFailure { WeLogger.e(TAG, "parse watched targets failed", it) }
                .getOrDefault(emptyList())
        }
        set(value) {
            WePrefs.putString(
                PREFS_TARGETS,
                runCatching { json.encodeToString(value) }.getOrDefault("[]")
            )
        }

    /** 设置（覆盖）被观察的好友列表；空列表等同于关闭通知。 */
    fun saveTargets(items: List<Pair<String, String>>) {
        targets = items.map { (wxId, name) -> WatchedTarget(wxId, name.ifBlank { wxId }) }
    }

    private var notifiedIds: Set<String> by WePrefs.prefOption(PREFS_NOTIFIED, emptySet())

    /** 同一条朋友圈只通知一次；保留最近 500 条，避免重启后旧动态反复通知。 */
    @Synchronized
    private fun rememberSnsId(snsId: Long): Boolean {
        val key = snsId.toString()
        if (key in notifiedIds) return false
        val updated = LinkedHashSet(notifiedIds)
        updated.add(key)
        while (updated.size > MAX_NOTIFIED) {
            val iterator = updated.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        notifiedIds = updated
        return true
    }

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        registerConfirmReceiver()
        runCatching { ensureChannel() }
            .onFailure { WeLogger.e(TAG, "create moments channel failed", it) }
        WeLogger.i(TAG, "moments notification ready (targets=${targets.size})")
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        unregisterConfirmReceiver()
    }

    override fun onInsert(table: String, values: ContentValues) = process(table, values)

    override fun onUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int
    ) = process(table, values)

    /** 诊断日志节流：避免每写一条朋友圈就刷屏。 */
    private val diagCounter = java.util.concurrent.atomic.AtomicLong(0)

    private fun process(table: String, values: ContentValues) {
        if (table != "SnsInfo") return
        // 微信不同版本/不同写入路径的字段名不完全一致，逐个兼容
        val owner = listOf("userName", "field_username", "username")
            .firstNotNullOfOrNull { key -> values.getAsString(key)?.trim()?.takeIf { it.isNotBlank() } }
            .orEmpty()
        if (owner.isBlank()) return
        val sourceType = values.getAsInteger("sourceType") ?: 0
        // bit 1 才是删除/隐藏标记；正常动态的 sourceType 可能是 0/2/8/10 等多种值，
        // 旧版用 `!= 0` 过滤会把大量新动态直接丢掉（这正是"通知没来"的嫌疑点）。
        if (sourceType and 2 != 0) return
        val snsId = values.getAsLong("snsId")
            ?: values.getAsLong("field_snsId")
            ?: values.getAsString("snsId")?.toLongOrNull()
            ?: return
        if (diagCounter.incrementAndGet() % 20L == 1L) {
            WeLogger.i(
                TAG,
                "SnsInfo write: owner=$owner sourceType=$sourceType snsId=$snsId " +
                        "watched=${targets.size} matched=${targets.any { it.wxId == owner }}"
            )
        }
        val target = targets.firstOrNull { it.wxId == owner } ?: return

        thread(name = "MomentsNotifyThread") {
            runCatching {
                val snsInfo = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: run {
                    WeLogger.w(TAG, "snsInfo unavailable for snsId=$snsId")
                    return@runCatching
                }
                if (WeMomentsApi.isDeleted(snsInfo)) return@runCatching
                // 拿到有效对象后才记账：偶发读取失败不应让这条动态永久失去通知机会
                if (!rememberSnsId(snsId)) return@runCatching
                val text = runCatching { WeMomentsApi.getContentText(snsInfo) }
                    .getOrNull().orEmpty().trim()
                sendNotification(target, snsId, text)
            }.onFailure { WeLogger.w(TAG, "process moments post failed for $owner/$snsId", it) }
        }
    }

    private fun ensureChannel() {
        val nm = HostInfo.application.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT < 26 || nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "WCX 朋友圈通知", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "你关注的好友发布朋友圈时的提醒"
                enableVibration(true)
                setShowBadge(true)
            }
        )
    }

    private fun sendNotification(target: WatchedTarget, snsId: Long, text: String) {
        val ctx = HostInfo.application
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel()

        val name = target.name.ifBlank { target.wxId }.ifBlank { "好友" }
        val title = "$name 发布了朋友圈"
        val body = text.takeIf { it.isNotBlank() }?.take(500) ?: "（这条朋友圈没有文字，可能是图片或视频）"

        val confirmIntent = Intent(ACTION_CONFIRM).apply {
            setPackage(PackageNames.WECHAT)
            putExtra(EXTRA_WXID, target.wxId)
            putExtra(EXTRA_SNS_ID, snsId)
        }
        var piFlags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) piFlags = piFlags or PendingIntent.FLAG_IMMUTABLE
        val confirmPi = PendingIntent.getBroadcast(ctx, snsId.toInt(), confirmIntent, piFlags)

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL_ID)
        } else {
            Notification.Builder(ctx)
        }
        builder.setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(
                Notification.BigTextStyle()
                    .bigText(body)
                    .setBigContentTitle(title)
                    .setSummaryText("朋友圈通知")
            )
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(confirmPi)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, android.R.drawable.ic_menu_view),
                    "我知道了",
                    confirmPi
                ).build()
            )

        nm.notify("$NOTIFY_TAG${target.wxId}", snsId.toInt(), builder.build())
        WeLogger.i(TAG, "moments notification sent: $name / $snsId / text=${body.take(40)}")
    }

    /** 设置页里的「发送测试通知」，用来确认通知渠道和确认按钮可用。 */
    fun sendTestNotification() {
        runCatching {
            sendNotification(WatchedTarget("", "测试好友"), -1L, "这是一条测试通知，点「我知道了」表示你已确认收到。")
        }.onFailure { WeLogger.e(TAG, "send test notification failed", it) }
    }

    /**
     * 模拟某个已配置好友发朋友圈：直接走通知发送链路（不依赖微信数据库写入）。
     * 装好后先点它，能收到带「我知道了」的通知即说明通知侧正常；若真实动态仍不通知，
     * 问题一定在数据库监听侧，看日志里的 `SnsInfo write:` 即可定位。
     */
    fun simulateFriendPost() {
        val target = targets.firstOrNull()
            ?: WatchedTarget("", "模拟好友")
        runCatching {
            sendNotification(
                target,
                -System.currentTimeMillis(),
                "这是一条模拟朋友圈动态，用于验证通知与确认按钮是否正常。"
            )
            WeLogger.i(TAG, "simulated friend post for ${target.wxId}")
        }.onFailure { WeLogger.e(TAG, "simulate friend post failed", it) }
    }

    // ─── 用户确认 ────────────────────────────────────────────────────────────

    private var confirmReceiver: BroadcastReceiver? = null

    private fun registerConfirmReceiver() {
        if (confirmReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val wxId = intent?.getStringExtra(EXTRA_WXID) ?: return
                val snsId = intent.getLongExtra(EXTRA_SNS_ID, -1L)
                runCatching {
                    val nm = HostInfo.application.getSystemService(Context.NOTIFICATION_SERVICE)
                            as? NotificationManager
                    nm?.cancel("$NOTIFY_TAG$wxId", snsId.toInt())
                    val name = targets.firstOrNull { it.wxId == wxId }?.name
                        ?: if (wxId.isBlank()) "测试好友" else wxId
                    showToast("已确认：$name 的朋友圈通知")
                    WeLogger.i(TAG, "user confirmed moments notification: $wxId / $snsId")
                }.onFailure { WeLogger.w(TAG, "handle moments confirm failed", it) }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                HostInfo.application,
                receiver,
                IntentFilter(ACTION_CONFIRM),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            confirmReceiver = receiver
        }.onFailure { WeLogger.e(TAG, "register confirm receiver failed", it) }
    }

    private fun unregisterConfirmReceiver() {
        confirmReceiver?.let { runCatching { HostInfo.application.unregisterReceiver(it) } }
        confirmReceiver = null
    }

    // ─── 设置界面 ─────────────────────────────────────────────────────────────

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context, fullScreen = true) {
            MomentsNotifyDialog(onDismiss = onDismiss)
        }
    }
}

@Composable
private fun MomentsNotifyDialog(onDismiss: () -> Unit) {
    val feature = MomentsNotification
    var items by remember { mutableStateOf(feature.targets) }
    var showPicker by remember { mutableStateOf(false) }
    var manualWxId by remember { mutableStateOf("") }
    var manualName by remember { mutableStateOf("") }

    var contacts by remember { mutableStateOf<List<IWeContact>>(emptyList()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            if (WeDatabaseApi.isReady) {
                val list: List<IWeContact> = runCatching {
                    WeDatabaseApi.getFriends() + WeDatabaseApi.getGroups() +
                        WeDatabaseApi.getOfficialAccounts()
                }.getOrDefault(emptyList())
                withContext(Dispatchers.Main) { contacts = list }
            }
        }
    }

    if (showPicker) {
        ContactsSelector(
            title = "选择要通知我的好友（可多选）",
            contacts = contacts,
            initialSelectedWxIds = items.map { it.wxId }.toSet(),
            showMultiSelectHint = true,
            onDismiss = { showPicker = false },
            onConfirm = { wxIds ->
                showPicker = false
                val old = items.associateBy { it.wxId }
                items = wxIds.map { id ->
                    MomentsNotification.WatchedTarget(
                        wxId = id,
                        name = old[id]?.name?.takeIf { it.isNotBlank() }
                            ?: contacts.firstOrNull { it.wxId == id }?.nickname?.takeIf { it.isNotBlank() }
                            ?: runCatching { WeDatabaseApi.getDisplayName(id) }.getOrNull().takeIf { !it.isNullOrBlank() && it != id }
                            ?: id
                    )
                }
            }
        )
        return
    }

    AlertDialogContent(
        title = { Text("好友朋友圈通知") },
        text = {
            DefaultColumn(scrollable = true) {
                Text(
                    "勾选好友后，他们发布朋友圈时会通知你；有文案会一并显示。点通知上的「我知道了」即确认已知晓。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { showPicker = true },
                        enabled = contacts.isNotEmpty(),
                        modifier = Modifier.weight(1f)
                    ) { Text("选择好友（可多选）") }
                    Button(
                        onClick = { feature.sendTestNotification() },
                        modifier = Modifier.weight(1f)
                    ) { Text("测试通知") }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { feature.simulateFriendPost() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("模拟好友发朋友圈（验证通知链路）") }
                }

                if (contacts.isEmpty()) {
                    Text(
                        "联系人数据库暂不可用，可手动输入微信ID添加：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = manualWxId,
                        onValueChange = { manualWxId = it.trim() },
                        label = { Text("微信ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = manualName,
                        onValueChange = { manualName = it },
                        label = { Text("备注名（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            val id = manualWxId.trim()
                            if (id.isBlank()) {
                                showToast("请输入微信ID")
                            } else if (items.any { it.wxId == id }) {
                                showToast("该好友已在列表中")
                            } else {
                                items = items + MomentsNotification.WatchedTarget(id, manualName.ifBlank { id })
                                manualWxId = ""
                                manualName = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("添加") }
                }

                if (items.isEmpty()) {
                    Text(
                        "还没有选择好友。选择后请点下方「保存」生效。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    items.forEach { target ->
                        ListItem(
                            headlineContent = { Text(target.name.ifBlank { target.wxId }) },
                            supportingContent = { Text(target.wxId) },
                            trailingContent = {
                                TextButton(onClick = { items = items.filterNot { it.wxId == target.wxId } }) {
                                    Text("移除")
                                }
                            }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                feature.saveTargets(items.map { it.wxId to it.name })
                showToast("已保存 ${items.size} 个好友")
                onDismiss()
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
