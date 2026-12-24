package com.mp3player

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.mp3player.data.network.ServerAccess
import com.mp3player.ui.viewmodel.MusicViewModel

/**
 * Owns the player's view model for the whole process. The queue lives in it, so playback, widgets,
 * headset buttons and Android Auto keep working after the activity is closed.
 */
class Mp3PlayerApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    override fun onCreate() {
        super.onCreate()
        ServerAccess.load(this, MusicViewModel.DEFAULT_SERVER_IP) // before playback, downloads or widgets use the server
    }

    /** The view model if something already created it; never starts it. Main thread only. */
    var activeViewModel: MusicViewModel? = null
        private set

    val musicViewModel: MusicViewModel
        get() = activeViewModel ?: ViewModelProvider(
            this, ViewModelProvider.AndroidViewModelFactory.getInstance(this)
        )[MusicViewModel::class.java].also { activeViewModel = it }
}
