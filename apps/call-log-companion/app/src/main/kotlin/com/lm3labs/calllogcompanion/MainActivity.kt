package com.lm3labs.calllogcompanion

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.lm3labs.calllogcompanion.data.CallLogRepository
import com.lm3labs.calllogcompanion.domain.CallLogAggregator
import com.lm3labs.calllogcompanion.domain.CallSummaryFormatter

/**
 * Pantalla única del MVP: explica la privacidad, permite pedir el permiso de
 * lectura del historial de llamadas y muestra el resumen local por contacto.
 * Todo el procesado ocurre en el dispositivo; no hay red ni persistencia.
 */
class MainActivity : Activity() {

    private val aggregator = CallLogAggregator()

    private lateinit var statusText: TextView
    private lateinit var permissionButton: Button
    private lateinit var refreshButton: Button
    private lateinit var summaryText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.tv_status)
        permissionButton = findViewById(R.id.btn_permission)
        refreshButton = findViewById(R.id.btn_refresh)
        summaryText = findViewById(R.id.tv_summary)

        permissionButton.setOnClickListener { requestCallLogPermission() }
        refreshButton.setOnClickListener { refreshSummary() }

        renderState()
    }

    private fun hasPermission(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    private fun requestCallLogPermission() {
        requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), REQUEST_CALL_LOG)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CALL_LOG) {
            renderState()
            if (hasPermission()) {
                refreshSummary()
            }
        }
    }

    private fun renderState() {
        if (hasPermission()) {
            permissionButton.isEnabled = false
            permissionButton.text = getString(R.string.permission_granted)
            refreshButton.isEnabled = true
            statusText.text = ""
            if (summaryText.text.isEmpty()) {
                summaryText.text = getString(R.string.summary_hint)
            }
        } else {
            permissionButton.isEnabled = true
            permissionButton.text = getString(R.string.btn_permission)
            refreshButton.isEnabled = false
            statusText.text = getString(R.string.status_denied)
            summaryText.text = getString(R.string.summary_hint)
        }
    }

    private fun refreshSummary() {
        if (!hasPermission()) {
            renderState()
            return
        }
        refreshButton.isEnabled = false
        summaryText.text = getString(R.string.loading)

        Thread {
            val calls = CallLogRepository.queryCalls(applicationContext)
            val summaries = aggregator.aggregate(calls)
            val text = CallSummaryFormatter.formatList(summaries)
            runOnUiThread {
                summaryText.text = text
                refreshButton.isEnabled = true
            }
        }.start()
    }

    companion object {
        private const val REQUEST_CALL_LOG = 1001
    }
}
