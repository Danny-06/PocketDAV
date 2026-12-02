package com.pocketdav.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.pocketdav.app.data.AppSettings
import com.pocketdav.app.data.ServerState
import com.pocketdav.app.data.ServerStatus
import com.pocketdav.app.data.SettingsRepository
import com.pocketdav.app.service.DavService

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = SettingsRepository.get(app)

    val settings = repo.settings
    val info = ServerState.info
    val stats = ServerState.stats
    val log = ServerState.log

    fun start() = DavService.start(getApplication())

    fun stop() = DavService.stop(getApplication())

    fun isActive() = info.value.status == ServerStatus.RUNNING || info.value.status == ServerStatus.STARTING

    fun update(transform: (AppSettings) -> AppSettings) = repo.update(transform)

    fun clearLog() = ServerState.clearLog()
}
