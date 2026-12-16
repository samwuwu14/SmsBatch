package com.example.smsbatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.SmsManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var input: EditText
    private lateinit var summary: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var onlyLabeled: CheckBox
    private lateinit var intervalEdit: EditText
    private lateinit var simGroup: RadioGroup
    private lateinit var simInfo: TextView
    private lateinit var prefs: SharedPreferences

    private data class SendTask(val item: DraftItem, val slot: Int = -1)

    private val items = mutableListOf<DraftItem>()
    private var sendQueue = ArrayDeque<SendTask>()
    private var pendingTasks: List<SendTask> = emptyList()
    private var sending = false
    private var isTestSend = false
    private var submitted = 0
    private var failed = 0
    private var nextRecordId = System.currentTimeMillis()
    private val handler = Handler(Looper.getMainLooper())

    companion object {
        private const val REQ_SEND_SMS = 1001
        private const val REQ_PHONE_STATE = 1002
        private const val KEY_RECORDS = "send_records"
        private const val MAX_RECORDS = 200
        private const val KEY_INPUT = "session_input"
        private const val KEY_ITEMS = "session_items"
        private const val KEY_DRAFTS = "session_drafts"
        private const val KEY_ONLY_LABELED = "session_only_labeled"
        private const val KEY_INTERVAL = "session_interval"
        private const val KEY_SIM = "session_sim"
        private const val KEY_TEST_NUMBER = "test_number"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        input = findViewById(R.id.input)
        summary = findViewById(R.id.summary)
        listContainer = findViewById(R.id.list)
        onlyLabeled = findViewById(R.id.onlyLabeled)
        intervalEdit = findViewById(R.id.interval)
        simGroup = findViewById(R.id.simGroup)
        simInfo = findViewById(R.id.simInfo)
        prefs = getSharedPreferences("sms_batch", Context.MODE_PRIVATE)

        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            loadSimInfo()
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQ_PHONE_STATE)
        }

        findViewById<Button>(R.id.btnParse).setOnClickListener { parseAndRender() }
        findViewById<Button>(R.id.btnSend).setOnClickListener { confirmBatchSend() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { confirmClearAll() }
        findViewById<Button>(R.id.btnRecords).setOnClickListener { showRecords() }
        findViewById<Button>(R.id.btnTest).setOnClickListener { showTestDialog() }

        restoreSession()
    }

    override fun onPause() {
        super.onPause()
        saveSession()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @SuppressLint("MissingPermission")
    private fun subscriptionForSlot(slot: Int): SubscriptionInfo? {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val manager = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            ?: return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                manager.getActiveSubscriptionInfoForSimSlotIndex(slot)
            } else {
                manager.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slot }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun airplaneModeOn(): Boolean = try {
        Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    } catch (e: Exception) {
        false
    }

    private fun simIssue(slot: Int): String? {
        if (airplaneModeOn()) return "飞行模式已开启"
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            val telephony = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (telephony != null) {
                val state = try {
                    telephony.getSimState(slot)
                } catch (e: Exception) {
                    TelephonyManager.SIM_STATE_UNKNOWN
                }
                if (state != TelephonyManager.SIM_STATE_READY) return "卡${slot + 1}未就绪"
            }
        }
        if (subscriptionForSlot(slot) == null) return "卡${slot + 1}无可用订阅"
        return null
    }

    private fun selectedSlot(): Int = when (simGroup.checkedRadioButtonId) {
        R.id.sim1 -> 0
        R.id.sim2 -> 1
        else -> -1
    }

    private fun selectedSimLabel(): String = when (selectedSlot()) {
        0 -> "卡1"
        1 -> "卡2"
        else -> "默认卡"
    }

    @SuppressLint("MissingPermission")
    private fun managerForSlot(slot: Int): SmsManager? {
        val info = subscriptionForSlot(slot) ?: return null
        return try {
            SmsManager.getSmsManagerForSubscriptionId(info.subscriptionId)
        } catch (e: Exception) {
            null
        }
    }

    private fun smsManagerForSend(): SmsManager {
        val slot = selectedSlot()
        if (slot >= 0) managerForSlot(slot)?.let { return it }
        return SmsManager.getDefault()
    }

    @SuppressLint("MissingPermission")
    private fun loadSimInfo() {
        val parts = mutableListOf<String>()
        for (slot in 0..1) {
            val info = subscriptionForSlot(slot) ?: continue
            val carrier = info.carrierName?.toString() ?: "未知运营商"
            val issue = simIssue(slot)
            val suffix = if (issue == null) "" else "（$issue）"
            parts.add("卡${slot + 1}：$carrier$suffix")
        }
        simInfo.text = if (parts.isEmpty()) {
            "未检测到 SIM 卡信息，将使用默认卡"
        } else {
            parts.joinToString("　")
        }
    }

    private fun intervalSeconds(): Int {
        return (intervalEdit.text.toString().toIntOrNull() ?: 3).coerceIn(0, 600)
    }

    private fun parseAndRender() {
        val parsed = SmsParser.parse(input.text.toString(), onlyLabeled.isChecked)
        val duplicates = parsed.groupBy { it.phone }.filter { it.value.size > 1 }
        if (duplicates.isEmpty()) {
            applyParsed(parsed)
            return
        }
        val dupCount = duplicates.values.sumOf { it.size }
        AlertDialog.Builder(this)
            .setTitle("发现重复号码")
            .setMessage(
                "有 ${duplicates.size} 个号码重复出现，共 $dupCount 条。" +
                    "要合并成一条（内容去重）还是保持分开？"
            )
            .setPositiveButton("合并") { _, _ -> applyParsed(SmsParser.mergeDuplicates(parsed)) }
            .setNegativeButton("保持分开") { _, _ -> applyParsed(parsed) }
            .show()
    }

    private fun applyParsed(parsed: List<ParsedSms>) {
        items.clear()
        items.addAll(parsed.map { DraftItem(it.phone, it.content, it.selected) })
        renderItems()
        summary.text = if (items.isEmpty()) {
            "未识别到电话号码，请检查内容格式"
        } else {
            "已解析 ${items.size} 条，可直接发送/跳转/删除，勾选后可一起发送"
        }
        saveSession()
    }

    private fun renderItems() {
        listContainer.removeAllViews()
        items.forEachIndexed { index, item ->
            listContainer.addView(buildItemView(index, item))
        }
    }

    private fun buildItemView(index: Int, item: DraftItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(14, 10, 14, 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val check = CheckBox(this).apply {
            isChecked = item.selected
            setOnCheckedChangeListener { _, checked -> item.selected = checked }
        }

        val label = TextView(this).apply {
            val status = when {
                item.sentVia == "app" -> "（已发送）"
                item.sentVia == "system" -> "（已跳转）"
                !SmsParser.isMobile(item.phone) -> "（固话）"
                else -> ""
            }
            text = "第 ${index + 1} 条 $status"
            textSize = 13f
            setTextColor(resources.getColor(R.color.text))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        head.addView(check)
        head.addView(label)
        card.addView(head)

        card.addView(EditText(this).apply {
            setText(item.phone)
            hint = "电话号码"
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 14f
            setTextColor(resources.getColor(R.color.text))
            background = null
            addTextChangedListener(watch { item.phone = it.trim() })
        })

        card.addView(EditText(this).apply {
            setText(item.content)
            hint = "短信内容"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            textSize = 13f
            setTextColor(resources.getColor(R.color.text))
            setBackgroundResource(R.drawable.bg_input)
            setPadding(10, 8, 10, 8)
            minLines = 2
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 4 }
            addTextChangedListener(watch { item.content = it })
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }

        val sendBtn = Button(this).apply {
            text = "发送"
            textSize = 12f
            setBackgroundResource(if (item.sent) R.drawable.bg_sent_button else R.drawable.bg_primary_button)
            setTextColor(if (item.sent) resources.getColor(R.color.hint) else resources.getColor(android.R.color.white))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { sendDraftInApp(item) }
        }

        val jumpBtn = Button(this).apply {
            text = "跳转发送"
            textSize = 12f
            setBackgroundResource(if (item.sent) R.drawable.bg_sent_button else R.drawable.bg_secondary_button)
            setTextColor(if (item.sent) resources.getColor(R.color.hint) else resources.getColor(R.color.primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = 6
                rightMargin = 6
            }
            setOnClickListener { jumpSendDraft(item) }
        }

        val delBtn = Button(this).apply {
            text = "删除"
            textSize = 12f
            setBackgroundResource(R.drawable.bg_sent_button)
            setTextColor(resources.getColor(R.color.hint))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (index < items.size) items.removeAt(index)
                renderItems()
                saveSession()
            }
        }

        row.addView(sendBtn)
        row.addView(jumpBtn)
        row.addView(delBtn)
        card.addView(row)

        return card
    }

    private fun watch(onChange: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { onChange(s?.toString() ?: "") }
    }

    private fun confirmClearAll() {
        if (items.isEmpty()) {
            toast("当前没有可清空的短信")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("一键清空")
            .setMessage("确定清空当前 ${items.size} 条短信吗？此操作不可恢复。")
            .setPositiveButton("清空") { _, _ ->
                items.clear()
                renderItems()
                summary.text = "已清空"
                saveSession()
                toast("已清空")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sendDraftInApp(draft: DraftItem) {
        if (sending) {
            toast("正在发送中，请稍候")
            return
        }
        if (draft.phone.isBlank() || draft.content.isBlank()) {
            toast("号码或内容不能为空")
            return
        }
        if (!SmsParser.isMobile(draft.phone)) {
            toast("固话通常无法接收短信，请用「跳转发送」")
            return
        }
        val slot = selectedSlot()
        if (slot >= 0) {
            val issue = simIssue(slot)
            if (issue != null) {
                toast("$issue，请换卡或改用默认卡")
                return
            }
        }
        queueSend(listOf(SendTask(draft)))
    }

    private fun jumpSendDraft(draft: DraftItem) {
        if (draft.phone.isBlank() || draft.content.isBlank()) {
            toast("号码或内容不能为空")
            return
        }
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:${draft.phone}")
            putExtra("sms_body", draft.content)
        }
        try {
            startActivity(intent)
            draft.sent = true
            draft.sentVia = "system"
            saveRecord(draft.phone, draft.content, "已跳转系统短信，请在系统短信中发送")
            renderItems()
            saveSession()
            toast("已跳转，请在系统短信中确认发送")
        } catch (e: ActivityNotFoundException) {
            toast("未找到系统短信应用")
        }
    }

    private fun confirmBatchSend() {
        if (sending) {
            toast("正在发送中，请稍候")
            return
        }
        val targets = items.filter { it.selected }
        if (targets.isEmpty()) {
            toast("请先勾选要发送的短信")
            return
        }
        val slot = selectedSlot()
        if (slot >= 0) {
            val issue = simIssue(slot)
            if (issue != null) {
                toast("$issue，请换卡或改用默认卡")
                return
            }
        }
        val landlines = targets.count { !SmsParser.isMobile(it.phone) }
        val message = StringBuilder()
        message.append("通过${selectedSimLabel()}发送勾选的 ${targets.size} 条短信，间隔 ${intervalSeconds()} 秒。")
        if (landlines > 0) message.append("\n其中 $landlines 条固话将跳过，请用跳转发送。")
        AlertDialog.Builder(this)
            .setTitle("确认发送")
            .setMessage(message.toString())
            .setPositiveButton("确认发送") { _, _ ->
                val mobiles = targets.filter { SmsParser.isMobile(it.phone) }
                if (mobiles.isEmpty()) {
                    toast("没有可发送的手机号，固话请用跳转发送")
                } else {
                    queueSend(mobiles.map { SendTask(it) })
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun queueSend(tasks: List<SendTask>) {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            pendingTasks = tasks
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SEND_SMS)
            return
        }
        sendQueue = ArrayDeque(tasks)
        submitted = 0
        failed = 0
        sending = true
        sendNext()
    }

    private fun sendNext() {
        val task = sendQueue.removeFirstOrNull()
        if (task == null) {
            sending = false
            val message = "完成：成功提交 $submitted 条，失败 $failed 条"
            summary.text = message
            toast(message)
            renderItems()
            return
        }

        val item = task.item
        val slot = if (task.slot >= 0) task.slot else selectedSlot()
        if (slot >= 0) {
            val issue = simIssue(slot)
            if (issue != null) {
                failed++
                saveRecord(item.phone, item.content, "卡${slot + 1}：$issue，已跳过")
                handler.postDelayed({ sendNext() }, intervalSeconds() * 1000L)
                return
            }
        }

        val status = try {
            if (item.phone.isBlank()) throw IllegalArgumentException("号码为空")
            if (item.content.isBlank()) throw IllegalArgumentException("内容为空")
            val manager = if (task.slot >= 0) {
                managerForSlot(task.slot) ?: SmsManager.getDefault()
            } else {
                smsManagerForSend()
            }
            val parts = manager.divideMessage(item.content)
            if (parts.size <= 1) {
                manager.sendTextMessage(item.phone, null, item.content, null, null)
            } else {
                manager.sendMultipartTextMessage(item.phone, null, parts, null, null)
            }
            submitted++
            task.item.sent = true
            task.item.sentVia = "app"
            renderItems()
            "已提交（${selectedSimLabel()}）"
        } catch (e: Exception) {
            failed++
            "提交失败：${e.message ?: "未知错误"}"
        }

        saveRecord(item.phone, item.content, status)
        summary.text = "发送中：成功 $submitted 条，失败 $failed 条，剩余 ${sendQueue.size} 条"
        saveSession()
        handler.postDelayed({ sendNext() }, intervalSeconds() * 1000L)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_SEND_SMS -> {
                val list = pendingTasks
                pendingTasks = emptyList()
                if (granted && list.isNotEmpty()) {
                    queueSend(list)
                } else if (!granted) {
                    toast("未获得短信权限，无法直接发送")
                }
            }
            REQ_PHONE_STATE -> {
                if (granted) loadSimInfo() else simInfo.text = "未授权，无法读取双卡信息"
            }
        }
    }

    private fun nextId(): Long = nextRecordId++

    private fun saveRecord(phone: String, content: String, status: String) {
        try {
            val array = JSONArray(prefs.getString(KEY_RECORDS, "[]") ?: "[]")
            val obj = JSONObject().apply {
                put("id", nextId())
                put("phone", phone)
                put("time", SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
                put("status", status)
                put("content", content.take(80).replace("\n", " "))
            }
            array.put(obj)
            while (array.length() > MAX_RECORDS) array.remove(0)
            prefs.edit().putString(KEY_RECORDS, array.toString()).apply()
        } catch (e: Exception) {
            // 记录失败不影响发送
        }
    }

    private fun showRecords() {
        val array = try {
            JSONArray(prefs.getString(KEY_RECORDS, "[]") ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
        if (array.length() == 0) {
            toast("暂无发送记录")
            return
        }
        val text = StringBuilder()
        for (i in array.length() - 1 downTo 0) {
            val obj = array.getJSONObject(i)
            text.append(obj.optString("time")).append("  ")
                .append(obj.optString("phone")).append("  ")
                .append(obj.optString("status")).append("\n")
                .append("  ").append(obj.optString("content")).append("\n\n")
        }
        AlertDialog.Builder(this)
            .setTitle("发送记录（最近 ${array.length()} 条）")
            .setMessage(text.toString())
            .setPositiveButton("清空") { _, _ ->
                prefs.edit().putString(KEY_RECORDS, "[]").apply()
                toast("已清空发送记录")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showTestDialog() {
        if (sending) {
            toast("正在发送中，请稍候")
            return
        }
        val edit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "输入你自己的手机号"
            setText(prefs.getString(KEY_TEST_NUMBER, "") ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("测试发送")
            .setMessage("将分别尝试用已检测到的 SIM 卡各发一条测试短信，收到后查看来源号码即可确认实际发卡。")
            .setView(edit)
            .setPositiveButton("开始测试") { _, _ ->
                val phone = edit.text.toString().trim()
                if (!SmsParser.isMobile(phone)) {
                    toast("请输入 11 位手机号")
                    return@setPositiveButton
                }
                if (airplaneModeOn()) {
                    toast("飞行模式已开启，请先关闭")
                    return@setPositiveButton
                }
                prefs.edit().putString(KEY_TEST_NUMBER, phone).apply()
                startTestSend(phone)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startTestSend(phone: String) {
        val slots = mutableListOf<Int>()
        for (slot in 0..1) {
            if (subscriptionForSlot(slot) != null) slots.add(slot)
        }
        if (slots.isEmpty()) {
            toast("未检测到可用 SIM 卡")
            return
        }
        isTestSend = true
        queueSend(slots.map { slot ->
            SendTask(DraftItem(phone, "[短信测试] 请求从卡${slot + 1}发送，请查看来源号码"), slot)
        })
    }

    private fun saveSession() {
        try {
            val itemsArray = JSONArray()
            items.forEach { item ->
                itemsArray.put(JSONObject().apply {
                    put("phone", item.phone)
                    put("content", item.content)
                    put("selected", item.selected)
                    put("sent", item.sent)
                    put("sentVia", item.sentVia)
                })
            }
            prefs.edit()
                .putString(KEY_INPUT, input.text.toString())
                .putString(KEY_ITEMS, itemsArray.toString())
                .putBoolean(KEY_ONLY_LABELED, onlyLabeled.isChecked)
                .putString(KEY_INTERVAL, intervalEdit.text.toString())
                .putInt(KEY_SIM, simGroup.checkedRadioButtonId)
                .apply()
        } catch (e: Exception) {
            // 暂存失败不影响功能
        }
    }

    private fun restoreSession() {
        try {
            input.setText(prefs.getString(KEY_INPUT, "") ?: "")
            val itemsArray = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
            for (i in 0 until itemsArray.length()) {
                val obj = itemsArray.getJSONObject(i)
                items.add(
                    DraftItem(
                        obj.optString("phone"),
                        obj.optString("content"),
                        obj.optBoolean("selected", true),
                        obj.optBoolean("sent", false),
                        obj.optString("sentVia", "")
                    )
                )
            }
            if (items.isEmpty()) {
                val draftsArray = JSONArray(prefs.getString(KEY_DRAFTS, "[]") ?: "[]")
                for (i in 0 until draftsArray.length()) {
                    val obj = draftsArray.getJSONObject(i)
                    items.add(
                        DraftItem(
                            obj.optString("phone"),
                            obj.optString("content"),
                            obj.optBoolean("selected", true),
                            obj.optBoolean("sent", false),
                            obj.optString("sentVia", "")
                        )
                    )
                }
            }
            onlyLabeled.isChecked = prefs.getBoolean(KEY_ONLY_LABELED, true)
            intervalEdit.setText(prefs.getString(KEY_INTERVAL, "3") ?: "3")
            simGroup.check(prefs.getInt(KEY_SIM, R.id.simDefault))
        } catch (e: Exception) {
            // 忽略损坏的暂存数据
        }
        renderItems()
        if (items.isNotEmpty()) {
            summary.text = "已恢复 ${items.size} 条短信（本地暂存）"
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
