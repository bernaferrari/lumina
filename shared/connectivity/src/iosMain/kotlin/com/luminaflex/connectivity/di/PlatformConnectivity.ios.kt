package com.luminaflex.connectivity.di

import com.luminaflex.connectivity.discovery.MdnsDiscovery
import com.luminaflex.connectivity.discovery.UnsupportedMdnsDiscovery

actual fun createMdnsDiscovery(): MdnsDiscovery = UnsupportedMdnsDiscovery("iOS")