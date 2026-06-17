package com.luminaflex.connectivity.di

import android.content.Context
import com.luminaflex.connectivity.discovery.AndroidNsdDiscovery
import com.luminaflex.connectivity.discovery.MdnsDiscovery
import org.koin.core.annotation.Single

@Single
fun provideMdnsDiscovery(context: Context): MdnsDiscovery = AndroidNsdDiscovery(context)