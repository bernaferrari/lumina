package com.lumina.connectivity.di

import com.lumina.connectivity.discovery.MdnsDiscovery
import com.lumina.connectivity.discovery.RustMdnsDiscovery

actual fun createMdnsDiscovery(): MdnsDiscovery = RustMdnsDiscovery()
