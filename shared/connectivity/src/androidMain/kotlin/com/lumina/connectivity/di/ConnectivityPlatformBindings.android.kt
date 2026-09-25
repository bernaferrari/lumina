package com.lumina.connectivity.di

import com.lumina.connectivity.discovery.MdnsDiscovery
import com.lumina.connectivity.discovery.RustMdnsDiscovery
import org.koin.core.annotation.Single

@Single
fun provideMdnsDiscovery(): MdnsDiscovery = RustMdnsDiscovery()
