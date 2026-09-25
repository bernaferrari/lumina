package com.lumina.connectivity.di

import com.lumina.connectivity.discovery.MdnsDiscovery
import com.lumina.connectivity.discovery.RustMdnsDiscovery
import com.lumina.connectivity.discovery.RustVncDiscovery
import com.lumina.connectivity.discovery.VncDiscovery
import org.koin.core.annotation.Single

@Single
fun provideMdnsDiscovery(): MdnsDiscovery = RustMdnsDiscovery()

@Single
fun provideVncDiscovery(): VncDiscovery = RustVncDiscovery()
