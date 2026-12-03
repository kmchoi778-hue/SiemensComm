package com.plcstudy.s7comm

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val client = S7Client()
    private val exec: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false

    // ---------- CPU 종류별 기본 랙/슬롯 ----------
    private data class CpuPreset(val label: String, val rack: Int, val slot: Int)

    private val cpuPresets = listOf(
        CpuPreset("S7-1200", 0, 1),
        CpuPreset("S7-1500", 0, 1),
        CpuPreset("S7-300", 0, 2),
        CpuPreset("S7-400", 0, 3),
        CpuPreset("직접 설정", -1, -1)
    )

    private val connTypes = listOf(
        "PG 접속 (기본)" to S7Client.CONN_PG,
        "OP 접속" to S7Client.CONN_OP,
        "S7 Basic" to S7Client.CONN_BASIC
    )

    // 형식 선택: 0번은 '자동'(주소 크기로 결정)
    private val typeChoices: List<S7Address.Type?> = listOf<S7Address.Type?>(null) + S7Address.Type.values().toList()

    // ---------- 모니터 목록 ----------
    private class Watch(val addr: S7Address, var radix: Int) {
        var value: String = "-"
        var error: Boolean = false
        var raw: ByteArray? = null
    }

    private val watches = ArrayList<Watch>()
    private val watchLines = ArrayList<String>()
    private lateinit var watchAdapter: ArrayAdapter<String>

    // ---------- 로그 ----------
    @Volatile private var logEnabled = true
    private val logLines = ArrayDeque<String>()
    private var logUpdatePending = false
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA)

    // ---------- 뷰 ----------
    private lateinit var spCpu: Spinner
    private lateinit var edtHost: EditText
    private lateinit var edtRack: EditText
    private lateinit var edtSlot: EditText
    private lateinit var spConnType: Spinner
    private lateinit var txtConn: TextView
    private lateinit var panelMonitor: View
    private lateinit var panelBlock: View
    private lateinit var panelCpu: View
    private lateinit var edtAddr: EditText
    private lateinit var spType: Spinner
    private lateinit var chkPoll: CheckBox
    private lateinit var edtInterval: EditText
    private lateinit var spBlkArea: Spinner
    private lateinit var edtBlkDb: EditText
    private lateinit var edtBlkStart: EditText
    private lateinit var edtBlkLen: EditText
    private lateinit var edtBlkWrite: EditText
    private lateinit var txtBlk: TextView
    private lateinit var txtCpu: TextView
    private lateinit var txtLog: TextView
    private lateinit var scrollLog: ScrollView

    /** 마지막으로 적용한 CPU 종류 (같은 항목이 다시 선택되면 랙/슬롯을 덮어쓰지 않음) */
    private var lastCpuPos = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarInsets()

        txtLog = findViewById(R.id.txtLog)
        scrollLog = findViewById(R.id.scrollLog)
        client.logger = S7Client.Logger { msg -> log(msg) }
        client.logFrames = false

        findViewById<CheckBox>(R.id.chkLog).setOnCheckedChangeListener { _, c -> logEnabled = c }
        findViewById<CheckBox>(R.id.chkFrames).setOnCheckedChangeListener { _, c -> client.logFrames = c }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            logLines.clear()
            txtLog.text = ""
        }

        panelMonitor = findViewById(R.id.panelMonitor)
        panelBlock = findViewById(R.id.panelBlock)
        panelCpu = findViewById(R.id.panelCpu)
        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, id ->
            panelMonitor.visibility = if (id == R.id.rbMonitor) View.VISIBLE else View.GONE
            panelBlock.visibility = if (id == R.id.rbBlock) View.VISIBLE else View.GONE
            panelCpu.visibility = if (id == R.id.rbCpu) View.VISIBLE else View.GONE
        }

        setupConnection()
        setupMonitor()
        setupBlock()
        setupCpu()
        loadSettings()
    }

    /** Android 15 이상 edge-to-edge 화면에서 상태바·내비게이션바·키보드에 가리지 않게 여백 추가 */
    private fun applySystemBarInsets() {
        if (Build.VERSION.SDK_INT < 35) return
        val root = findViewById<View>(R.id.rootLayout)
        val header = findViewById<View>(R.id.txtHeader)
        val content = findViewById<View>(R.id.contentRoot)
        val headerTop = header.paddingTop
        val padL = content.paddingLeft
        val padR = content.paddingRight
        val padB = content.paddingBottom
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            header.setPadding(header.paddingLeft, headerTop + bars.top, header.paddingRight, header.paddingBottom)
            content.setPadding(padL + bars.left, content.paddingTop, padR + bars.right, padB + maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        root.requestApplyInsets()
    }

    // =====================================================================
    // 연결
    // =====================================================================
    private fun setupConnection() {
        spCpu = findViewById(R.id.spCpu)
        edtHost = findViewById(R.id.edtHost)
        edtRack = findViewById(R.id.edtRack)
        edtSlot = findViewById(R.id.edtSlot)
        spConnType = findViewById(R.id.spConnType)
        txtConn = findViewById(R.id.txtConn)

        spCpu.adapter = spinnerAdapter(cpuPresets.map { it.label })
        spCpu.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == lastCpuPos) return
                lastCpuPos = position
                val p = cpuPresets[position]
                if (p.rack >= 0) {
                    edtRack.setText(p.rack.toString())
                    edtSlot.setText(p.slot.toString())
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        spConnType.adapter = spinnerAdapter(connTypes.map { it.first })

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            val cfg = readConfig() ?: return@setOnClickListener
            saveSettings()
            txtConn.text = "… 연결 중"
            exec.execute {
                try {
                    doConnect(cfg)
                } catch (e: Exception) {
                    log("연결 실패: ${e.message ?: e.javaClass.simpleName}")
                }
                main.post { updateConn() }
            }
        }

        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            chkPoll.isChecked = false
            exec.execute {
                client.close()
                log("연결 끊음")
                main.post { updateConn() }
            }
        }
    }

    private data class Config(val host: String, val rack: Int, val slot: Int, val connType: Int)

    private fun readConfig(): Config? {
        val host = edtHost.text.toString().trim()
        val rack = edtRack.text.toString().toIntOrNull()
        val slot = edtSlot.text.toString().toIntOrNull()
        if (host.isEmpty()) { toast("PLC IP 주소를 입력하세요"); return null }
        if (rack == null || rack !in 0..7) { toast("랙 번호는 0~7 입니다"); return null }
        if (slot == null || slot !in 0..31) { toast("슬롯 번호는 0~31 입니다"); return null }
        return Config(host, rack, slot, connTypes[spConnType.selectedItemPosition].second)
    }

    /** 작업 스레드에서 호출 */
    private fun doConnect(c: Config) {
        log("연결 시도: ${c.host}:102")
        client.connect(c.host, 102, c.rack, c.slot, c.connType, 3000)
    }

    /** 작업 스레드에서 호출: 끊겨 있으면 자동 연결 */
    private fun ensureConnected(c: Config) {
        if (!client.isConnected) doConnect(c)
    }

    private fun updateConn() {
        if (client.isConnected) {
            txtConn.text = "● 연결됨 (PDU ${client.pduLength})"
            txtConn.setTextColor(0xFF2E7D32.toInt())
        } else {
            txtConn.text = "○ 끊김"
            txtConn.setTextColor(0xFF757575.toInt())
        }
    }

    /**
     * 통신 작업 실행 (한 번에 하나). 작업 안에서 끊겨 있으면 자동으로 연결.
     * @return 실행했으면 true, 다른 작업 중이라 건너뛰었으면 false
     */
    private fun runComm(work: () -> Unit): Boolean {
        if (busy) return false
        val cfg = readConfig() ?: run { chkPoll.isChecked = false; return false }
        busy = true
        exec.execute {
            try {
                ensureConnected(cfg)
                work()
            } catch (e: S7Exception) {
                log("⚠ ${e.message}")
                main.post { toast(e.message ?: "PLC 오류") }
            } catch (e: Exception) {
                client.close()
                val msg = "통신 오류: ${e.message ?: e.javaClass.simpleName}"
                log("⚠ $msg")
                main.post {
                    if (chkPoll.isChecked) chkPoll.isChecked = false
                    toast(msg)
                }
            } finally {
                busy = false
                main.post { updateConn() }
            }
        }
        return true
    }

    private fun runCommOrToast(work: () -> Unit) {
        if (!runComm(work)) toast("다른 통신 중입니다")
    }

    // =====================================================================
    // 모니터
    // =====================================================================
    private fun setupMonitor() {
        edtAddr = findViewById(R.id.edtAddr)
        spType = findViewById(R.id.spType)
        chkPoll = findViewById(R.id.chkPoll)
        edtInterval = findViewById(R.id.edtInterval)

        spType.adapter = spinnerAdapter(typeChoices.map { it?.name ?: "자동" })

        val list = findViewById<ListView>(R.id.listWatch)
        watchAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, watchLines) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.typeface = Typeface.MONOSPACE
                v.textSize = 15f
                v.minHeight = 0
                v.setPadding(12, 16, 12, 16)
                val w = watches.getOrNull(position)
                v.setTextColor(
                    when {
                        w == null -> 0xFF212121.toInt()
                        w.error -> 0xFFC62828.toInt()
                        w.addr.isBit && w.value == "TRUE" -> 0xFF2E7D32.toInt()
                        else -> 0xFF212121.toInt()
                    }
                )
                return v
            }
        }
        list.adapter = watchAdapter
        list.setOnItemClickListener { _, _, pos, _ -> showWriteDialog(pos) }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            showItemMenu(pos)
            true
        }

        findViewById<Button>(R.id.btnAdd).setOnClickListener { addWatch() }
        findViewById<Button>(R.id.btnReadOnce).setOnClickListener {
            if (watches.isEmpty()) toast("먼저 주소를 추가하세요")
            else if (!readWatches()) toast("다른 통신 중입니다")
        }

        chkPoll.setOnCheckedChangeListener { _, checked ->
            main.removeCallbacks(pollRunnable)
            if (checked) {
                if (watches.isEmpty()) {
                    toast("먼저 주소를 추가하세요")
                    chkPoll.isChecked = false
                    return@setOnCheckedChangeListener
                }
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                main.post(pollRunnable)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        refreshWatchList()
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!chkPoll.isChecked) return
            readWatches()
            val interval = (edtInterval.text.toString().toIntOrNull() ?: 500).coerceAtLeast(100)
            main.postDelayed(this, interval.toLong())
        }
    }

    private fun addWatch() {
        val text = edtAddr.text.toString()
        val forced = typeChoices[spType.selectedItemPosition]
        val addr = try {
            S7Address.parse(text, forced)
        } catch (e: IllegalArgumentException) {
            AlertDialog.Builder(this).setTitle("주소 확인").setMessage(e.message).setPositiveButton("확인", null).show()
            return
        }
        watches.add(Watch(addr, 0))
        edtAddr.setText("")
        spType.setSelection(0)
        refreshWatchList()
        saveSettings()
        if (client.isConnected) readWatches()
    }

    /** 목록 전체 읽기. 다른 통신 중이면 false */
    private fun readWatches(): Boolean {
        val snapshot = ArrayList(watches)
        if (snapshot.isEmpty()) return true
        return runComm {
            val results = client.readVars(snapshot.map { it.addr })
            main.post {
                for (i in snapshot.indices) {
                    val w = snapshot[i]
                    val r = results[i]
                    if (r.data != null) {
                        w.raw = r.data
                        w.value = w.addr.format(r.data, w.radix)
                        w.error = false
                    } else {
                        w.raw = null
                        w.value = "⚠ ${r.error}"
                        w.error = true
                    }
                }
                refreshWatchList()
            }
        }
    }

    private fun refreshWatchList() {
        watchLines.clear()
        if (watches.isEmpty()) {
            watchLines.add("(주소를 입력하고 '추가'를 누르세요)")
        } else {
            for (w in watches) {
                watchLines.add(String.format("%-14s %-5s %s", w.addr.toString(), w.addr.type.name, w.value))
            }
        }
        watchAdapter.notifyDataSetChanged()
    }

    private fun showWriteDialog(pos: Int) {
        val w = watches.getOrNull(pos) ?: return
        val a = w.addr
        if (a.isBit) {
            AlertDialog.Builder(this)
                .setTitle("$a 쓰기")
                .setMessage("현재 값: ${w.value}")
                .setPositiveButton("TRUE (1)") { _, _ -> writeWatch(w, byteArrayOf(1)) }
                .setNegativeButton("FALSE (0)") { _, _ -> writeWatch(w, byteArrayOf(0)) }
                .setNeutralButton("취소", null)
                .show()
            return
        }
        val input = EditText(this)
        input.inputType = if (a.type == S7Address.Type.REAL)
            InputType.TYPE_CLASS_TEXT else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        val raw = w.raw
        if (raw != null) input.setText(a.format(raw, if (a.type == S7Address.Type.REAL) 0 else w.radix))
        input.selectAll()
        val hint = when (a.type) {
            S7Address.Type.REAL -> "실수 (예: 12.5, -0.25)"
            S7Address.Type.CHAR -> "문자 'A' 또는 0~255"
            else -> "10진수, 16진수(16#FF), 2진수(2#1010)"
        }
        AlertDialog.Builder(this)
            .setTitle("$a (${a.type}) 쓰기")
            .setMessage(hint)
            .setView(input)
            .setPositiveButton("쓰기") { _, _ ->
                val bytes = try {
                    a.encode(input.text.toString())
                } catch (e: IllegalArgumentException) {
                    toast(e.message ?: "값 형식 오류")
                    return@setPositiveButton
                }
                writeWatch(w, bytes)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun writeWatch(w: Watch, bytes: ByteArray) {
        val started = runComm {
            client.writeVar(w.addr, bytes)
            log("쓰기 완료: ${w.addr} ← ${w.addr.format(bytes, 0)}")
            val r = client.readVars(listOf(w.addr))[0]
            main.post {
                if (r.data != null) {
                    w.raw = r.data
                    w.value = w.addr.format(r.data, w.radix)
                    w.error = false
                }
                refreshWatchList()
            }
        }
        if (!started) {
            // 주기 읽기 중이면 잠시 뒤 다시 시도
            main.postDelayed({ writeWatch(w, bytes) }, 60)
        }
    }

    private fun showItemMenu(pos: Int) {
        val w = watches.getOrNull(pos) ?: return
        val items = arrayOf("10진수로 표시", "16진수로 표시", "2진수로 표시", "위로 이동", "삭제", "전체 삭제")
        AlertDialog.Builder(this)
            .setTitle(w.addr.toString())
            .setItems(items) { _, which ->
                when (which) {
                    0, 1, 2 -> {
                        w.radix = which
                        w.raw?.let { w.value = w.addr.format(it, w.radix) }
                    }
                    3 -> if (pos > 0) {
                        watches.removeAt(pos)
                        watches.add(pos - 1, w)
                    }
                    4 -> watches.removeAt(pos)
                    5 -> {
                        AlertDialog.Builder(this)
                            .setMessage("모니터 목록을 모두 지울까요?")
                            .setPositiveButton("지우기") { _, _ ->
                                watches.clear()
                                chkPoll.isChecked = false
                                refreshWatchList()
                                saveSettings()
                            }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                }
                refreshWatchList()
                saveSettings()
            }
            .show()
    }

    // =====================================================================
    // 블록 (연속 바이트 읽기/쓰기)
    // =====================================================================
    private val blkAreas = listOf(
        "DB (데이터 블록)" to S7Address.AREA_DB,
        "M (메모리)" to S7Address.AREA_M,
        "I (입력)" to S7Address.AREA_I,
        "Q (출력)" to S7Address.AREA_Q
    )

    private fun setupBlock() {
        spBlkArea = findViewById(R.id.spBlkArea)
        edtBlkDb = findViewById(R.id.edtBlkDb)
        edtBlkStart = findViewById(R.id.edtBlkStart)
        edtBlkLen = findViewById(R.id.edtBlkLen)
        edtBlkWrite = findViewById(R.id.edtBlkWrite)
        txtBlk = findViewById(R.id.txtBlk)

        spBlkArea.adapter = spinnerAdapter(blkAreas.map { it.first })
        spBlkArea.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                edtBlkDb.isEnabled = blkAreas[position].second == S7Address.AREA_DB
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnBlkRead).setOnClickListener {
            val area = blkAreas[spBlkArea.selectedItemPosition].second
            val db = edtBlkDb.text.toString().toIntOrNull() ?: 0
            val start = edtBlkStart.text.toString().toIntOrNull()
            val len = edtBlkLen.text.toString().toIntOrNull()
            if (area == S7Address.AREA_DB && db !in 1..65535) { toast("DB 번호는 1~65535"); return@setOnClickListener }
            if (start == null || start !in 0..65535) { toast("시작 바이트는 0~65535"); return@setOnClickListener }
            if (len == null || len !in 1..4096) { toast("길이는 1~4096 바이트"); return@setOnClickListener }
            runCommOrToast {
                    val d = client.readArea(area, db, start, len)
                    val text = hexDump(start, d)
                    val title = blockTitle(area, db, start, len)
                    log("블록 읽기 완료: $title")
                    main.post { txtBlk.text = "$title\n$text" }
                }
        }

        findViewById<Button>(R.id.btnBlkWrite).setOnClickListener {
            val area = blkAreas[spBlkArea.selectedItemPosition].second
            val db = edtBlkDb.text.toString().toIntOrNull() ?: 0
            val start = edtBlkStart.text.toString().toIntOrNull()
            if (area == S7Address.AREA_DB && db !in 1..65535) { toast("DB 번호는 1~65535"); return@setOnClickListener }
            if (start == null || start !in 0..65535) { toast("시작 바이트는 0~65535"); return@setOnClickListener }
            val bytes = parseHexBytes(edtBlkWrite.text.toString())
            if (bytes == null) { toast("16진수 바이트를 공백으로 구분해 입력하세요 (예: 01 0A FF)"); return@setOnClickListener }
            val title = blockTitle(area, db, start, bytes.size)
            AlertDialog.Builder(this)
                .setTitle("블록 쓰기")
                .setMessage("$title\n에 ${bytes.size}바이트를 씁니다.\n${S7Client.hex(bytes)}")
                .setPositiveButton("쓰기") { _, _ ->
                    runCommOrToast {
                            client.writeArea(area, db, start, bytes)
                            log("블록 쓰기 완료: $title")
                            main.post { toast("쓰기 완료") }
                        }
                }
                .setNegativeButton("취소", null)
                .show()
        }
    }

    private fun blockTitle(area: Int, db: Int, start: Int, len: Int): String {
        val a = if (area == S7Address.AREA_DB) "DB$db" else S7Address.areaName(area)
        return "$a  바이트 $start ~ ${start + len - 1} (${len}바이트)"
    }

    private fun hexDump(start: Int, d: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i < d.size) {
            sb.append(String.format("%5d |", start + i))
            val end = minOf(i + 8, d.size)
            for (k in i until end) sb.append(String.format(" %02X", d[k].toInt() and 0xFF))
            for (k in end until i + 8) sb.append("   ")
            sb.append(" | ")
            for (k in i until end) {
                val c = d[k].toInt() and 0xFF
                sb.append(if (c in 0x20..0x7E) c.toChar() else '.')
            }
            sb.append('\n')
            i += 8
        }
        return sb.toString().trimEnd()
    }

    private fun parseHexBytes(text: String): ByteArray? {
        val tokens = text.split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.size > 4096) return null
        val out = ByteArray(tokens.size)
        for ((i, t0) in tokens.withIndex()) {
            val t = t0.removePrefix("16#").removePrefix("0x").removePrefix("0X")
            if (t.isEmpty() || t.length > 2) return null
            val v = t.toIntOrNull(16) ?: return null
            out[i] = v.toByte()
        }
        return out
    }

    // =====================================================================
    // CPU
    // =====================================================================
    private fun setupCpu() {
        txtCpu = findViewById(R.id.txtCpu)

        findViewById<Button>(R.id.btnCpuInfo).setOnClickListener {
            runCommOrToast {
                    val lines = client.readCpuInfo()
                    val state = try { client.readCpuState() } catch (e: S7Exception) { "(읽기 불가)" }
                    val text = (lines + "운전 상태: $state" + "PDU 크기: ${client.pduLength}").joinToString("\n")
                    log("CPU 정보 읽기 완료")
                    main.post { txtCpu.text = text }
                }
        }

        findViewById<Button>(R.id.btnCpuState).setOnClickListener {
            runCommOrToast {
                    val state = client.readCpuState()
                    log("운전 상태: $state")
                    main.post { txtCpu.text = "운전 상태: $state" }
                }
        }

        findViewById<Button>(R.id.btnPlcStop).setOnClickListener {
            confirmControl("PLC를 STOP 합니다", "설비가 멈춥니다. 안전을 확인한 뒤 진행하세요.") {
                client.plcStop()
                log("STOP 명령 전송")
                Thread.sleep(500)
                val state = try { client.readCpuState() } catch (e: S7Exception) { "?" }
                main.post { txtCpu.text = "STOP 명령 완료\n운전 상태: $state" }
            }
        }

        findViewById<Button>(R.id.btnPlcRun).setOnClickListener {
            confirmControl("PLC를 RUN 합니다", "프로그램이 실행되어 설비가 움직일 수 있습니다. 안전을 확인한 뒤 진행하세요.") {
                client.plcRun()
                log("RUN 명령 전송")
                Thread.sleep(1000)
                val state = try { client.readCpuState() } catch (e: S7Exception) { "?" }
                main.post { txtCpu.text = "RUN 명령 완료\n운전 상태: $state" }
            }
        }
    }

    private fun confirmControl(title: String, msg: String, work: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("실행") { _, _ ->
                chkPoll.isChecked = false
                runCommOrToast(work)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // =====================================================================
    // 설정 저장
    // =====================================================================
    private fun saveSettings() {
        val sb = StringBuilder()
        for (w in watches) {
            sb.append(w.addr.toString()).append('|').append(w.addr.type.name).append('|').append(w.radix).append('\n')
        }
        getSharedPreferences("s7", Context.MODE_PRIVATE).edit()
            .putInt("cpu", spCpu.selectedItemPosition)
            .putString("host", edtHost.text.toString().trim())
            .putString("rack", edtRack.text.toString())
            .putString("slot", edtSlot.text.toString())
            .putInt("connType", spConnType.selectedItemPosition)
            .putString("watches", sb.toString())
            .apply()
    }

    private fun loadSettings() {
        val p = getSharedPreferences("s7", Context.MODE_PRIVATE)
        if (p.contains("host")) {
            lastCpuPos = p.getInt("cpu", 0).coerceIn(0, cpuPresets.size - 1)
            spCpu.setSelection(lastCpuPos, false)
            edtHost.setText(p.getString("host", ""))
            edtRack.setText(p.getString("rack", "0"))
            edtSlot.setText(p.getString("slot", "1"))
            spConnType.setSelection(p.getInt("connType", 0).coerceIn(0, connTypes.size - 1), false)
        }
        val saved = p.getString("watches", null)
        if (saved == null) {
            // 처음 실행할 때 보여줄 예시
            for ((a, t) in listOf("DB1.DBX0.0" to null, "DB1.DBW2" to null, "DB1.DBD4" to S7Address.Type.REAL, "MW10" to null, "Q0.0" to null)) {
                watches.add(Watch(S7Address.parse(a, t), 0))
            }
        } else {
            for (line in saved.split('\n')) {
                val f = line.split('|')
                if (f.size < 3) continue
                try {
                    val type = S7Address.Type.valueOf(f[1])
                    watches.add(Watch(S7Address.parse(f[0], type), f[2].toIntOrNull() ?: 0))
                } catch (e: Exception) {
                    // 잘못된 항목은 건너뜀
                }
            }
        }
        refreshWatchList()
    }

    // =====================================================================
    // 공통
    // =====================================================================
    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> {
        val a = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return a
    }

    private fun log(msg: String) {
        if (!logEnabled) return
        val now = System.currentTimeMillis()
        main.post {
            logLines.addLast("${timeFmt.format(Date(now))}  $msg")
            while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
            if (!logUpdatePending) {
                logUpdatePending = true
                main.postDelayed({
                    logUpdatePending = false
                    txtLog.text = logLines.joinToString("\n")
                    scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
                }, 100)
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        super.onPause()
        saveSettings()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        exec.execute { client.close() }
        exec.shutdown()
        super.onDestroy()
    }

    companion object {
        const val MAX_LOG_LINES = 300
    }
}
