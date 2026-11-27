package com.frost.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address

class HomeWifiMonitor(
    context: Context,
    private val onHomeWifiAvailable: (Network) -> Unit,
    private val onHomeWifiLost: () -> Unit
) {
    companion object {
        private const val PREFS_NAME = "companion_wifi_prefs"
        private const val KEY_ONLY_HOME = "only_home_wifi"
        private const val KEY_HOME_GATEWAY = "home_gateway"
        private const val KEY_HOME_SSID = "home_ssid"
        private const val KEY_FORCE_NOTIF = "force_notif_mode"
        private const val KEY_LAST_TV_IP = "last_tv_ip"
        private const val KEY_LAST_TV_PORT = "last_tv_port"

        fun isForceNotificationMode(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_FORCE_NOTIF, false)

        fun setForceNotificationMode(ctx: Context, enabled: Boolean) {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_FORCE_NOTIF, enabled).apply()
        }

        fun saveLastTvEndpoint(ctx: Context, ip: String, port: String) {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_TV_IP, ip)
                .putString(KEY_LAST_TV_PORT, port)
                .apply()
        }

        fun getLastTvEndpoint(ctx: Context): Pair<String, String>? {
            val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val ip = sp.getString(KEY_LAST_TV_IP, null) ?: return null
            val port = sp.getString(KEY_LAST_TV_PORT, "45455") ?: "45455"
            return ip to port
        }
    }

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile private var activeHomeNetwork: Network? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = evaluate(network)

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            evaluate(network)

        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
            evaluate(network)

        override fun onLost(network: Network) {
            if (activeHomeNetwork == network) {
                activeHomeNetwork = null
                onHomeWifiLost()
            }
        }
    }

    fun getActiveWifiNetwork(): Network? = activeHomeNetwork

    fun start() {
        if (registered) return
        registered = true
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        cm.registerNetworkCallback(req, callback)
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { cm.unregisterNetworkCallback(callback) }
        activeHomeNetwork = null
    }

    fun recheckCurrent() {
        val current = activeHomeNetwork
        if (current != null) {
            evaluate(current)
        } else {
            @Suppress("DEPRECATION")
            cm.allNetworks.forEach { net ->
                val caps = cm.getNetworkCapabilities(net)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    evaluate(net)
                }
            }
        }
    }

    private fun evaluate(network: Network) {
        val lp = cm.getLinkProperties(network)
        val gateway = extractIpv4Gateway(lp) ?: return
        val ssid = extractCleanSsid(cm.getNetworkCapabilities(network))

        if (matchesHomePolicy(gateway, ssid)) {
            if (activeHomeNetwork != network) {
                activeHomeNetwork = network
                onHomeWifiAvailable(network)
            }
        } else if (activeHomeNetwork == network) {
            activeHomeNetwork = null
            onHomeWifiLost()
        }
    }

    private fun matchesHomePolicy(currentGateway: String, currentSsid: String?): Boolean {
        if (!prefs.getBoolean(KEY_ONLY_HOME, false)) return true

        val savedSsid = prefs.getString(KEY_HOME_SSID, null)
        val savedGateway = prefs.getString(KEY_HOME_GATEWAY, null)
        if (savedSsid.isNullOrEmpty() && savedGateway.isNullOrEmpty()) return true

        if (!currentSsid.isNullOrEmpty() && !savedSsid.isNullOrEmpty()) {
            return currentSsid == savedSsid
        }
        return !savedGateway.isNullOrEmpty() && currentGateway == savedGateway
    }

    fun bindCurrentWifiAsHome(): String? {
        @Suppress("DEPRECATION")
        val wifiNet = cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null

        val gateway = extractIpv4Gateway(cm.getLinkProperties(wifiNet)) ?: return null
        val ssid = extractCleanSsid(cm.getNetworkCapabilities(wifiNet))

        prefs.edit()
            .putBoolean(KEY_ONLY_HOME, true)
            .putString(KEY_HOME_GATEWAY, gateway)
            .putString(KEY_HOME_SSID, ssid)
            .apply()

        recheckCurrent()
        return if (ssid != null) "$ssid (网关 $gateway)" else "网关 $gateway (免定位模式)"
    }

    fun clearHomeBinding() {
        prefs.edit()
            .putBoolean(KEY_ONLY_HOME, false)
            .remove(KEY_HOME_GATEWAY)
            .remove(KEY_HOME_SSID)
            .apply()
        recheckCurrent()
    }

    fun getBindingSummary(): String {
        if (!prefs.getBoolean(KEY_ONLY_HOME, false)) return "任意局域网 Wi-Fi 均激活（移动数据下自动休眠）"
        val ssid = prefs.getString(KEY_HOME_SSID, null)
        val gw = prefs.getString(KEY_HOME_GATEWAY, null) ?: "未设置"
        return if (!ssid.isNullOrEmpty()) "仅限家庭 Wi-Fi：$ssid ($gw)" else "仅限家庭网关：$gw"
    }

    private fun extractIpv4Gateway(lp: LinkProperties?): String? {
        if (lp == null) return null
        for (route in lp.routes) {
            val gw = route.gateway
            if (route.isDefaultRoute && gw is Inet4Address && !gw.isLoopbackAddress) {
                return gw.hostAddress
            }
        }
        for (la in lp.linkAddresses) {
            val addr = la.address
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                return addr.hostAddress?.substringBeforeLast(".")
            }
        }
        return null
    }

    private fun extractCleanSsid(caps: NetworkCapabilities?): String? {
        val fromCaps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (caps?.transportInfo as? WifiInfo)?.ssid
        } else null
        val raw = fromCaps ?: runCatching {
            @Suppress("DEPRECATION")
            wm.connectionInfo?.ssid
        }.getOrNull() ?: return null

        val cleaned = raw.trim('"')
        return if (cleaned.isEmpty() || cleaned.contains("unknown ssid", ignoreCase = true)) null else cleaned
    }
}
