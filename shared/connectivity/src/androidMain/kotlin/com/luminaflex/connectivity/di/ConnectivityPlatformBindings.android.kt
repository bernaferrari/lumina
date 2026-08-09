package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.MdnsDiscovery
import com.luminaflex.connectivity.discovery.RustMdnsDiscovery
import org.koin.core.annotation.Single

@Single
fun provideMdnsDiscovery(): MdnsDiscovery = RustMdnsDiscovery()
