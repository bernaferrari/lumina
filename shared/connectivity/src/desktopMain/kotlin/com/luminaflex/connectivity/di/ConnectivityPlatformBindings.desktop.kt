package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.JvmMdnsDiscovery
import com.luminaflex.connectivity.discovery.MdnsDiscovery
import org.koin.core.annotation.Single

@Single
fun provideMdnsDiscovery(): MdnsDiscovery = JvmMdnsDiscovery()