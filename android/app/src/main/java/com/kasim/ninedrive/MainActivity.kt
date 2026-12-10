package com.kasim.ninedrive

import android.os.Bundle
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(BackupPlugin::class.java)
        super.onCreate(savedInstanceState)
        BackupScheduler.schedule(this)
    }
}
