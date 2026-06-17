package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.JvmMdnsDiscovery
import com.luminaflex.connectivity.discovery.MdnsDiscovery

actual fun createMdnsDiscovery(): MdnsDiscovery = JvmMdnsDiscovery()