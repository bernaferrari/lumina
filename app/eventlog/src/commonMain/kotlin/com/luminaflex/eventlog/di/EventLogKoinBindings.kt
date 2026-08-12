package com.luminaflex.eventlog.di

import com.luminaflex.eventlog.JsonlEventLogWriter
import com.luminaflex.eventlog.RuntimeHealthRecorder
import com.luminaflex.eventlog.resolveInteractionLogPath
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
