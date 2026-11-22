// SPDX-License-Identifier: GPL-3.0-or-later
package live.ditto.transports;

import live.ditto.transports.java.DittoConnect;

/** Synthetic test double; not the Ditto SDK. */
public final class DittoTransportConfig {
    private final DittoPeerToPeer peerToPeer = new DittoPeerToPeer();
    private final DittoConnect connect = new DittoConnect();

    public DittoPeerToPeer getPeerToPeer() { return peerToPeer; }
    public DittoConnect getConnect() { return connect; }

    @Override public DittoTransportConfig clone() {
        DittoTransportConfig copy = new DittoTransportConfig();
        copy.getPeerToPeer().getBluetoothLe().setEnabled(peerToPeer.getBluetoothLe().getEnabled());
        copy.getPeerToPeer().getWifiAware().setEnabled(peerToPeer.getWifiAware().getEnabled());
        copy.getPeerToPeer().getLan().setEnabled(peerToPeer.getLan().getEnabled());
        copy.getConnect().setWebsocketUrls(new java.util.HashSet<>(connect.getWebsocketUrls()));
        copy.getConnect().setTcpServers(new java.util.HashSet<>(connect.getTcpServers()));
        copy.getConnect().setRetryIntervalMs(connect.getRetryIntervalMs());
        return copy;
    }
}
