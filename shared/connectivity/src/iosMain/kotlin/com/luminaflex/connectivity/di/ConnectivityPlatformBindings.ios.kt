package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.MdnsDiscovery
import com.luminaflex.connectivity.discovery.UnsupportedMdnsDiscovery
import org.koin.core.annotation.Single

@Single
fun provideMdnsDiscovery(): MdnsDiscovery = UnsupportedMdnsDiscovery("iOS")