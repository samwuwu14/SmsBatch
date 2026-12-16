package com.example.smsbatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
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
    private lateinit var draftTitle: TextView
    private lateinit var draftListContainer: LinearLayout
    private lateinit var onlyLabeled: CheckBox
    private lateinit var intervalEdit: EditText
    private lateinit var simGroup: RadioGroup
    private lateinit var simInfo: TextView
    private lateinit var prefs: SharedPreferences

    private data class SendTask(val sms: ParsedSms, val slot: Int = -1)

    private val items = mutableListOf<ParsedSms>()
    private val drafts = mutableListOf<DraftItem>()
    private var sendQueue = ArrayDeque<SendTask>()
    private var pendingSendList: List<ParsedSms> = emptyList()
    private var sending = false
    private var isTestSend = false
    private var submitted = 0
    private var failed = 0
    private var nextRecordId = System.currentTimeMillis()
    private val handler = Handler(Looper.getMainLooper())

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(EXTRA_RECORD_ID, -1L)
            if (id < 0L) return
            val status = if (resultCode == Activity.RESULT_OK) {
                "已送达 " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            } else {
                val reason = smsError(resultCode)
                toast("发送失败：$reason，可换「默认卡」或另一张卡重试")
                "发送失败：$reason"
            }
            updateRecordStatus(id, status)
        }
    }

    companion object {
        private const val REQ_SEND_SMS = 1001
        private const val REQ_PHONE_STATE = 1002
        private const val KEY_RECORDS = "send_records"
        private const val MAX_RECORDS = 200
        private const val ACTION_SMS_SENT = "com.example.smsbatch.SMS_SENT"
        private const val EXTRA_RECORD_ID = "record_id"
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
        draftTitle = findViewById(R.id.draftTitle)
        draftListContainer = findViewById(R.id.draftList)
        onlyLabeled = findViewById(R.id.onlyLabeled)
        intervalEdit = findViewById(R.id.interval)
        simGroup = findViewById(R.id.simGroup)
        simInfo = findViewById(R.id.simInfo)
        prefs = getSharedPreferences("sms_batch", Context.MODE_PRIVATE)

        val filter = IntentFilter(ACTION_SMS_SENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sentReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(sentReceiver, filter)
        }

        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            loadSimInfo()
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQ_PHONE_STATE)
        }

        findViewById<Button>(R.id.btnParse).setOnClickListener { parseAndRender() }
        findViewById<Button>(R.id.btnSend).setOnClickListener { confirmAndSend() }
        findViewById<Button>(R.id.btnDraft).setOnClickListener { generateDrafts() }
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
        try {
            unregisterReceiver(sentReceiver)
        } catch (e: Exception) {
            // 未注册时忽略
        }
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
                if (state != TelephonyManager.SIM_STATE_READY) {
                    return "卡${slot + 1}未就绪"
                }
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

    private fun smsError(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "通用失败"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "无服务"
        SmsManager.RESULT_ERROR_NULL_PDU -> "PDU 为空"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "无线电关闭"
        else -> "错误码 $code"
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
        items.addAll(parsed)
        renderItems()
        summary.text = if (items.isEmpty()) {
            "未识别到电话号码，请检查内容格式"
        } else {
            "已解析 ${items.size} 条短信，勾选后可编辑并选择发送方式"
        }
        saveSession()
    }

    private fun renderItems() {
        listContainer.removeAllViews()
        items.forEachIndexed { index, item ->
            listContainer.addView(buildItemView(index, item))
        }
    }

    private fun buildItemView(index: Int, item: ParsedSms): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(14, 12, 14, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }

        card.addView(TextView(this).apply {
            val tag = if (SmsParser.isMobile(item.phone)) "" else "（固话）"
            text = "第 ${index + 1} 条 $tag"
            textSize = 12f
            setTextColor(resources.getColor(R.color.hint))
        })

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val check = CheckBox(this).apply {
            isChecked = item.selected
            setOnCheckedChangeListener { _, checked -> item.selected = checked }
        }

        val phoneEdit = EditText(this).apply {
            setText(item.phone)
            hint = "电话号码"
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 15f
            setTextColor(resources.getColor(R.color.text))
            background = null
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(watch { item.phone = it.trim() })
        }

        val draftOne = Button(this).apply {
            text = "存草稿"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { addDraft(item.phone, item.content) }
        }

        head.addView(check)
        head.addView(phoneEdit)
        head.addView(draftOne)
        card.addView(head)

        card.addView(EditText(this).apply {
            setText(item.content)
            hint = "短信内容"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            textSize = 14f
            setTextColor(resources.getColor(R.color.text))
            setBackgroundResource(R.drawable.bg_input)
            setPadding(10, 8, 10, 8)
            minLines = 2
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 6 }
            addTextChangedListener(watch { item.content = it })
        })

        return card
    }

    private fun watch(onChange: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { onChange(s?.toString() ?: "") }
    }

    private fun intervalSeconds(): Int {
        return (intervalEdit.text.toString().toIntOrNull() ?: 3).coerceIn(0, 600)
    }

    private fun confirmAndSend() {
        if (sending) {
            toast("正在发送中，请稍候")
            return
        }
        val selected = items.filter { it.selected }
        if (selected.isEmpty()) {
            toast("请先勾选要发送的短信")
            return
        }

        val mobiles = selected.filter { SmsParser.isMobile(it.phone) }
        val landlines = selected.filter { !SmsParser.isMobile(it.phone) }
        val message = StringBuilder()
        message.append("通过${selectedSimLabel()}向 ${mobiles.size} 个手机号发送，每条间隔 ${intervalSeconds()} 秒。")
        if (landlines.isNotEmpty()) {
            message.append("\n\n其中 ${landlines.size} 个固话号码不会直接发送，请存为草稿后处理。")
        }
        message.append("\n请确认号码和内容无误。")

        AlertDialog.Builder(this)
            .setTitle("确认发送")
            .setMessage(message.toString())
            .setPositiveButton("确认发送") { _, _ ->
                landlines.forEach { saveRecord(it.phone, it.content, "固话已跳过，请用草稿", nextId()) }
                if (mobiles.isEmpty()) {
                    toast("没有可直发的手机号，固话请存为草稿")
                } else {
                    startSend(mobiles)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startSend(list: List<ParsedSms>) {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            pendingSendList = list.toList()
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SEND_SMS)
            return
        }
        sendQueue = ArrayDeque(list.map { SendTask(it) })
        submitted = 0
        failed = 0
        sending = true
        isTestSend = false
        sendNext()
    }

    private fun sentPendingIntent(id: Long): PendingIntent {
        val broadcast = Intent(ACTION_SMS_SENT).apply {
            setPackage(packageName)
            putExtra(EXTRA_RECORD_ID, id)
        }
        return PendingIntent.getBroadcast(
            this,
            (id % Int.MAX_VALUE).toInt(),
            broadcast,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun sendNext() {
        val task = sendQueue.removeFirstOrNull()
        if (task == null) {
            sending = false
            val message = if (isTestSend) {
                "测试完成：已提交 $submitted 条，请查看收到短信的来源号码"
            } else {
                "已提交 $submitted 条，失败 $failed 条；送达结果会更新到记录"
            }
            summary.text = message
            toast(message)
            return
        }

        val item = task.sms
        val slot = if (task.slot >= 0) task.slot else selectedSlot()
        val id = nextId()
        if (slot >= 0) {
            val issue = simIssue(slot)
            if (issue != null) {
                failed++
                saveRecord(item.phone, item.content, "卡${slot + 1}：$issue，已跳过", id)
                toast("卡${slot + 1}：$issue，已跳过，请换卡后重试")
                handler.postDelayed({ sendNext() }, intervalSeconds() * 1000L)
                return
            }
        }

        val callback = sentPendingIntent(id)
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
                manager.sendTextMessage(item.phone, null, item.content, callback, null)
            } else {
                val callbacks = ArrayList<PendingIntent>()
                repeat(parts.size) { callbacks.add(callback) }
                manager.sendMultipartTextMessage(item.phone, null, parts, callbacks, null)
            }
            submitted++
            "已提交"
        } catch (e: Exception) {
            failed++
            toast("提交失败：${e.message ?: "未知错误"}，可换卡重试")
            "提交失败：${e.message ?: "未知错误"}"
        }

        saveRecord(item.phone, item.content, status, id)
        summary.text = "发送中：已提交 $submitted 条，失败 $failed 条，剩余 ${sendQueue.size} 条"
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
                if (granted) {
                    val list = pendingSendList
                    pendingSendList = emptyList()
                    if (list.isNotEmpty()) startSend(list)
                } else {
                    pendingSendList = emptyList()
                    toast("未获得短信权限，无法直接发送")
                }
            }
            REQ_PHONE_STATE -> {
                if (granted) loadSimInfo() else simInfo.text = "未授权，无法读取双卡信息"
            }
        }
    }

    private fun nextId(): Long = nextRecordId++

    private fun saveRecord(phone: String, content: String, status: String, id: Long) {
        try {
            val array = JSONArray(prefs.getString(KEY_RECORDS, "[]") ?: "[]")
            val obj = JSONObject().apply {
                put("id", id)
                put("phone", phone)
                put("time", SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
                put("status", status)
                put("content", content.take(80).replace("\n", " "))
            }
            array.put(obj)
            while (array.length() > MAX_RECORDS) array.remove(0)
            prefs.edit().putString(KEY_RECORDS, array.toString()).apply()
        } catch (e: Exception) {
            // 记录失败不影响短信发送
        }
    }

    private fun updateRecordStatus(id: Long, status: String) {
        try {
            val array = JSONArray(prefs.getString(KEY_RECORDS, "[]") ?: "[]")
            var updated = false
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                if (obj.optLong("id", -1L) == id) {
                    obj.put("status", status)
                    updated = true
                    break
                }
            }
            if (updated) prefs.edit().putString(KEY_RECORDS, array.toString()).apply()
        } catch (e: Exception) {
            // 忽略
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
            .setMessage(
                "将分别尝试用已检测到的 SIM 卡各发一条测试短信。" +
                    "收到后查看短信来源号码，即可确认实际从哪张卡发出。"
            )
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
        sendQueue = ArrayDeque(slots.map { slot ->
            SendTask(
                ParsedSms(phone, "[短信测试] 请求从卡${slot + 1}发送，请查看来源号码"),
                slot
            )
        })
        submitted = 0
        failed = 0
        sending = true
        isTestSend = true
        sendNext()
    }

    private fun addDraft(phone: String, content: String) {
        drafts.add(DraftItem(phone, content))
        renderDrafts()
        saveSession()
        toast("已存为草稿")
    }

    private fun generateDrafts() {
        val selected = items.filter { it.selected }
        if (selected.isEmpty()) {
            toast("请先勾选要生成草稿的短信")
            return
        }
        selected.forEach { drafts.add(DraftItem(it.phone, it.content)) }
        renderDrafts()
        saveSession()
        toast("已生成 ${selected.size} 条草稿")
    }

    private fun renderDrafts() {
        draftTitle.text = "短信草稿（${drafts.size}）"
        draftListContainer.removeAllViews()
        drafts.forEachIndexed { index, draft ->
            draftListContainer.addView(buildDraftView(index, draft))
        }
    }

    private fun buildDraftView(index: Int, draft: DraftItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(14, 12, 14, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }

        card.addView(TextView(this).apply {
            text = "草稿 ${index + 1}"
            textSize = 12f
            setTextColor(resources.getColor(R.color.hint))
        })

        card.addView(EditText(this).apply {
            setText(draft.phone)
            hint = "电话号码"
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 15f
            setTextColor(resources.getColor(R.color.text))
            background = null
            addTextChangedListener(watch { draft.phone = it.trim() })
        })

        card.addView(EditText(this).apply {
            setText(draft.content)
            hint = "短信内容"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            textSize = 14f
            setTextColor(resources.getColor(R.color.text))
            setBackgroundResource(R.drawable.bg_input)
            setPadding(10, 8, 10, 8)
            minLines = 2
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 6 }
            addTextChangedListener(watch { draft.content = it })
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }

        row.addView(Button(this).apply {
            text = "发送"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { confirmSendDraft(draft) }
        })

        row.addView(Button(this).apply {
            text = "删除"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 12 }
            setOnClickListener {
                if (index < drafts.size) drafts.removeAt(index)
                renderDrafts()
                saveSession()
            }
        })

        card.addView(row)
        return card
    }

    private fun confirmSendDraft(draft: DraftItem) {
        if (sending) {
            toast("正在发送中，请稍候")
            return
        }
        if (draft.phone.isBlank() || draft.content.isBlank()) {
            toast("号码或内容不能为空")
            return
        }
        val message = if (SmsParser.isMobile(draft.phone)) {
            "通过${selectedSimLabel()}发送到 ${draft.phone}\n\n${draft.content.take(60)}"
        } else {
            "固话通常无法接收短信，仍要尝试发送到 ${draft.phone} 吗？\n\n${draft.content.take(60)}"
        }
        AlertDialog.Builder(this)
            .setTitle("发送草稿")
            .setMessage(message)
            .setPositiveButton("发送") { _, _ ->
                startSend(listOf(ParsedSms(draft.phone, draft.content, true)))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveSession() {
        try {
            val itemsArray = JSONArray()
            items.forEach { item ->
                itemsArray.put(JSONObject().apply {
                    put("phone", item.phone)
                    put("content", item.content)
                    put("selected", item.selected)
                })
            }
            val draftsArray = JSONArray()
            drafts.forEach { draft ->
                draftsArray.put(JSONObject().apply {
                    put("phone", draft.phone)
                    put("content", draft.content)
                })
            }
            prefs.edit()
                .putString(KEY_INPUT, input.text.toString())
                .putString(KEY_ITEMS, itemsArray.toString())
                .putString(KEY_DRAFTS, draftsArray.toString())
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
                    ParsedSms(
                        obj.optString("phone"),
                        obj.optString("content"),
                        obj.optBoolean("selected", true)
                    )
                )
            }
            val draftsArray = JSONArray(prefs.getString(KEY_DRAFTS, "[]") ?: "[]")
            for (i in 0 until draftsArray.length()) {
                val obj = draftsArray.getJSONObject(i)
                drafts.add(DraftItem(obj.optString("phone"), obj.optString("content")))
            }
            onlyLabeled.isChecked = prefs.getBoolean(KEY_ONLY_LABELED, true)
            intervalEdit.setText(prefs.getString(KEY_INTERVAL, "3") ?: "3")
            simGroup.check(prefs.getInt(KEY_SIM, R.id.simDefault))
        } catch (e: Exception) {
            // 忽略损坏的暂存数据
        }
        renderItems()
        renderDrafts()
        if (items.isNotEmpty() || drafts.isNotEmpty()) {
            summary.text = "已恢复 ${items.size} 条短信、${drafts.size} 条草稿（本地暂存）"
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
