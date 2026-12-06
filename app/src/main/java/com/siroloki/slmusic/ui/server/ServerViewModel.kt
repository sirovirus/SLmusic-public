package com.siroloki.slmusic.ui.server

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.siroloki.slmusic.data.db.AppDatabase
import kotlinx.coroutines.flow.*

class ServerViewModel(application: Application) : AndroidViewModel(application) {
    val servers = AppDatabase.get(application).servers().observe().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val favorites = AppDatabase.get(application).favorites().observe()
}
