package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.AndroidNsdDiscovery
import com.luminaflex.connectivity.discovery.MdnsDiscovery
import org.koin.mp.KoinPlatform.getKoin

actual fun createMdnsDiscovery(): MdnsDiscovery {
    val context = getKoin().get<android.content.Context>()
    return AndroidNsdDiscovery(context)
}