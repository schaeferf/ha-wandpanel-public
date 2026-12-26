package de.schaefer.wandpanel;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

/** Kleine Netzwerkhelfer. */
final class Netz {

    private Netz() {}

    /** Erste eigene IPv4-Adresse, die kein Loopback ist (WLAN bevorzugt). */
    static String eigeneIp() {
        String erste = "";
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface ni : ifs) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ni.getName().startsWith("wlan")) return ip;
                        if (erste.isEmpty()) erste = ip;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return erste;
    }
}
