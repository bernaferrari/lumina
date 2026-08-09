package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.MdnsDiscovery
import com.luminaflex.connectivity.discovery.RustMdnsDiscovery

actual fun createMdnsDiscovery(): MdnsDiscovery = RustMdnsDiscovery()
