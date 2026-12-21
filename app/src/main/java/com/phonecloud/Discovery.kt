package com.phonecloud

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address

/** Lets workers find the hub automatically on the same network (mDNS / NSD). */
class Discovery(ctx: Context) {
    private val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var reg: NsdManager.RegistrationListener? = null
    private var disc: NsdManager.DiscoveryListener? = null

    fun register(port: Int, name: String) {
        val info = NsdServiceInfo()
        info.serviceName = name
        info.serviceType = "_phonecloud._tcp."
        info.setPort(port)
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        reg = l
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Core.log("Discovery register failed: ${e.message}")
        }
    }

    fun unregister() {
        try {
            reg?.let { nsd.unregisterService(it) }
        } catch (e: Exception) {
        }
        reg = null
    }

    fun find(onFound: (String, Int) -> Unit) {
        stopFind()
        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                if (!i.serviceType.contains("phonecloud")) return
                try {
                    nsd.resolveService(i, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                        override fun onServiceResolved(s: NsdServiceInfo) {
                            val h = s.host
                            if (h is Inet4Address) {
                                val ip = h.hostAddress
                                if (ip != null) onFound(ip, s.port)
                            }
                        }
                    })
                } catch (e: Exception) {
                }
            }
        }
        disc = l
        try {
            nsd.discoverServices("_phonecloud._tcp.", NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Core.log("Discovery failed: ${e.message}")
        }
    }

    fun stopFind() {
        try {
            disc?.let { nsd.stopServiceDiscovery(it) }
        } catch (e: Exception) {
        }
        disc = null
    }
}
