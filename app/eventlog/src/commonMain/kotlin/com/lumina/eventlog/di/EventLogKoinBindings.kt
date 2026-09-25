package com.lumina.eventlog.di

import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.eventlog.RuntimeHealthRecorder
import com.lumina.eventlog.resolveInteractionLogPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.annotation.Named
import org.koin.core.annotation.Single

@Single
@Named("eventLog")
fun provideEventLogScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

@Single
fun provideJsonlEventLogWriter(): JsonlEventLogWriter = JsonlEventLogWriter(resolveInteractionLogPath())

@Single
fun provideRuntimeHealthRecorder(): RuntimeHealthRecorder = RuntimeHealthRecorder()
