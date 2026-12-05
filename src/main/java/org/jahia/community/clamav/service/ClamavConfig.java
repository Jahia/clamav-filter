package org.jahia.community.clamav.service;

import java.util.Dictionary;
import org.jahia.community.clamav.ClamavConstants;
import org.jahia.community.clamav.ClamavValidation;
import org.osgi.framework.Constants;
import org.osgi.service.cm.ConfigurationException;
import org.osgi.service.cm.ManagedService;
import org.osgi.service.component.annotations.Component;

@Component(immediate = true, service = {ClamavConfig.class, ManagedService.class}, property = Constants.SERVICE_PID + "=org.jahia.community.clamav")
public class ClamavConfig implements ManagedService {

    private volatile String host = ClamavConstants.DEFAULT_HOST;
    private volatile int port = ClamavConstants.DEFAULT_PORT;
    private volatile int connectionTimeout = ClamavConstants.DEFAULT_CONNECTION_TIMEOUT;
    private volatile int readTimeout = ClamavConstants.DEFAULT_READ_TIMEOUT;
    private volatile long maxBufferedBytes = defaultMaxBufferedBytes();

    /**
     * The default total for request bodies buffered at the same time: a quarter of the JVM maximum
     * heap, and never less than the per-request limit so that a single upload of the largest
     * accepted size always fits.
     */
    public static long defaultMaxBufferedBytes() {
        return Math.max(ClamavConstants.DEFAULT_MAX_SCAN_BYTES,
                Runtime.getRuntime().maxMemory() / ClamavConstants.DEFAULT_BUFFERED_HEAP_DIVISOR);
    }

    @Override
    public void updated(Dictionary<String, ?> dictionary) throws ConfigurationException {
        // Per the ManagedService contract, a null dictionary means the configuration was
        // deleted (e.g. the .cfg file was removed), so revert to the compiled-in defaults.
        // Keeping the last-known values instead would leave a deleted configuration silently
        // in force — the operator sees no config yet the module still points at the old host.
        if (dictionary == null) {
            resetToDefaults();
            return;
        }
        final String newHost = parseString(dictionary, "host", host);
        final int newPort = parseInt(dictionary, "port", port);
        final int newConn = parseInt(dictionary, "connection_timeout", connectionTimeout);
        final int newRead = parseInt(dictionary, "read_timeout", readTimeout);
        final long newMaxBuffered = parseLong(dictionary, "max_buffered_bytes", maxBufferedBytes);
        // Validate the host on this path too — not just in the GraphQL save mutation. A config
        // pushed directly through ConfigurationAdmin (e.g. a .cfg file) would otherwise install an
        // empty or malformed host that only fails later as an opaque socket-connect error.
        if (!ClamavValidation.isValidHost(newHost)) {
            throw new ConfigurationException("host", "invalid host");
        }
        if (newPort < ClamavConstants.MIN_PORT || newPort > ClamavConstants.MAX_PORT) {
            throw new ConfigurationException("port", "out of range");
        }
        if (newConn <= 0 || newConn > ClamavConstants.MAX_TIMEOUT_MS
                || newRead <= 0 || newRead > ClamavConstants.MAX_TIMEOUT_MS) {
            throw new ConfigurationException("timeout", "out of range");
        }
        if (newMaxBuffered < ClamavConstants.DEFAULT_MAX_SCAN_BYTES) {
            throw new ConfigurationException("max_buffered_bytes",
                    "must be at least the per-request limit of " + ClamavConstants.DEFAULT_MAX_SCAN_BYTES + " bytes");
        }
        this.host = newHost;
        this.port = newPort;
        this.connectionTimeout = newConn;
        this.readTimeout = newRead;
        this.maxBufferedBytes = newMaxBuffered;
    }

    private void resetToDefaults() {
        this.host = ClamavConstants.DEFAULT_HOST;
        this.port = ClamavConstants.DEFAULT_PORT;
        this.connectionTimeout = ClamavConstants.DEFAULT_CONNECTION_TIMEOUT;
        this.readTimeout = ClamavConstants.DEFAULT_READ_TIMEOUT;
        this.maxBufferedBytes = defaultMaxBufferedBytes();
    }

    private static String parseString(Dictionary<String, ?> d, String key, String fallback) {
        final Object v = d.get(key);
        return (v == null) ? fallback : v.toString();
    }

    private static int parseInt(Dictionary<String, ?> d, String key, int fallback) throws ConfigurationException {
        final Object v = d.get(key);
        if (v == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException e) {
            throw new ConfigurationException(key, "not an integer", e);
        }
    }

    private static long parseLong(Dictionary<String, ?> d, String key, long fallback) throws ConfigurationException {
        final Object v = d.get(key);
        if (v == null) {
            return fallback;
        }
        try {
            return Long.parseLong(v.toString().trim());
        } catch (NumberFormatException e) {
            throw new ConfigurationException(key, "not an integer", e);
        }
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public int getConnectionTimeout() {
        return connectionTimeout;
    }

    public int getReadTimeout() {
        return readTimeout;
    }

    /** Total bytes that request bodies buffered for scanning may hold at the same time. */
    public long getMaxBufferedBytes() {
        return maxBufferedBytes;
    }
}
