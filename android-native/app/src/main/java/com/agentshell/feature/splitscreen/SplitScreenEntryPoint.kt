package com.agentshell.feature.splitscreen

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.agentshell.data.remote.WebSocketService
import com.agentshell.data.repository.ChatRepository
import com.agentshell.data.repository.ChatActivityRepository
import com.agentshell.data.repository.HostRepository
import com.agentshell.data.services.TerminalService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SplitScreenEntryPoint {
    fun okHttpClient(): OkHttpClient
    fun audioService(): com.agentshell.data.services.AudioService
    fun transcriptionQueue(): com.agentshell.data.services.TranscriptionQueueService
    fun preferences(): com.agentshell.data.local.PreferencesDataStore
    fun terminalService(): TerminalService
    fun webSocketService(): WebSocketService
    fun chatRepository(): ChatRepository
    fun chatActivityRepository(): ChatActivityRepository
    fun offlineCacheRepository(): com.agentshell.data.repository.OfflineCacheRepository
    fun hostRepository(): HostRepository
    fun chatSubmissionStore(): com.agentshell.feature.chat.ChatSubmissionStore
}

@Composable
fun rememberSplitScreenServices(): SplitScreenEntryPoint {
    val context = LocalContext.current.applicationContext
    return remember {
        EntryPointAccessors.fromApplication(context, SplitScreenEntryPoint::class.java)
    }
}
