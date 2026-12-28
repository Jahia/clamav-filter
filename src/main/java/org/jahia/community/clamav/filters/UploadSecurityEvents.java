package org.jahia.community.clamav.filters;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServletRequest;
import org.jahia.services.content.JCRSessionFactory;
import org.jahia.services.usermanager.JahiaUser;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Posts each refused upload on the OSGi event bus, for a module that keeps a security log, such as
 * Security Event Log.
 *
 * <p>The delivery is asynchronous, and nobody has to listen: with no consumer the event is dropped. A
 * failure to post never changes the answer to the upload. An event never holds the name or the content
 * of a file.
 */
@Component(service = UploadSecurityEvents.class, immediate = true)
public class UploadSecurityEvents {

    /** Why an upload is refused, and how many events of this kind one node posts in a minute. */
    enum Refusal {
        MALWARE("malware", 100),
        SCANNER_UNAVAILABLE("scannerUnavailable", 10),
        TOO_LARGE("tooLarge", 10),
        BUFFER_FULL("bufferFull", 10),
        SCAN_ERROR("scanError", 10);

        private final String reason;
        private final int eventsPerMinute;

        Refusal(String reason, int eventsPerMinute) {
            this.reason = reason;
            this.eventsPerMinute = eventsPerMinute;
        }

        int eventsPerMinute() {
            return eventsPerMinute;
        }
    }

    /** The malware events that one address posts in a minute: one client must not hide the upload of another. */
    static final int MALWARE_EVENTS_PER_ADDRESS = 10;
    /** The most addresses that the limit remembers. The oldest one leaves first. */
    private static final int MAX_ADDRESSES = 10_000;
    /** The longest text of an IPv6 address. */
    private static final int MAX_ADDRESS_LENGTH = 45;
    /** jahia-sudo puts the name of the real user here when the request runs as another account. */
    static final String SUDO_REAL_USER = "org.jahia.community.sudo.realUser";

    static final String TOPIC = "org/jahia/community/security/audit/UPLOAD_REFUSED";

    private static final Logger LOGGER = LoggerFactory.getLogger(UploadSecurityEvents.class);
    private static final long MINUTE_MILLIS = 60_000L;
    /** Control and format characters, and the line and paragraph separators of Unicode. */
    private static final Pattern UNSAFE_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Cf}\\u2028\\u2029]");

    private final AtomicReference<EventAdmin> eventAdmin = new AtomicReference<>();
    private final Supplier<String> currentUser;
    private final LongSupplier clock;
    private final Map<Refusal, Budget> budgets = new EnumMap<>(Refusal.class);
    private final Map<String, Budget> malwareBudgets = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Budget> eldest) {
            return size() > MAX_ADDRESSES;
        }
    };

    public UploadSecurityEvents() {
        this(null, UploadSecurityEvents::currentUserName, System::currentTimeMillis);
    }

    /** Visible for testing. */
    UploadSecurityEvents(EventAdmin eventAdmin, Supplier<String> currentUser, LongSupplier clock) {
        this.eventAdmin.set(eventAdmin);
        this.currentUser = currentUser;
        this.clock = clock;
        for (Refusal refusal : Refusal.values()) {
            budgets.put(refusal, new Budget(refusal.eventsPerMinute()));
        }
    }

    /** Optional: the filter must refuse an upload even if the event bus is not there. */
    @Reference(cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC,
            policyOption = ReferencePolicyOption.GREEDY)
    public void setEventAdmin(EventAdmin service) {
        eventAdmin.set(service);
    }

    /** Clears the bus only if it is still this one: OSGi can give the new bus before it takes the old one away. */
    public void unsetEventAdmin(EventAdmin service) {
        eventAdmin.compareAndSet(service, null);
    }

    /**
     * Posts a refused upload. It never throws.
     *
     * @param malwareName the name of the malware, or null when there is none
     */
    void uploadRefused(HttpServletRequest request, Refusal refusal, String malwareName) {
        final EventAdmin admin = eventAdmin.get();
        if (admin == null) {
            return;
        }
        final long silenced = admit(refusal, request.getRemoteAddr());
        if (silenced == Budget.REFUSED) {
            return;
        }
        try {
            final Map<String, Object> properties = new HashMap<>();
            putUsers(properties, request);
            put(properties, "sourceIp", request.getRemoteAddr());
            put(properties, "path", withoutParameters(request.getRequestURI()));
            put(properties, "method", request.getMethod());
            // Not "signature": Security Event Log leaves out a field whose name can mean a secret.
            put(properties, "malwareName", malwareName);
            properties.put("reason", refusal.reason);
            properties.put("outcome", "denied");
            properties.put("category", "malware");
            if (silenced > 0) {
                properties.put("silencedEvents", silenced);
            }
            admin.postEvent(new Event(TOPIC, properties));
        } catch (RuntimeException ex) {
            LOGGER.warn("Cannot post the security event of a refused upload: {}", ex.toString());
        }
    }

    /** Returns {@link Budget#REFUSED}, or the number of events that the limits left out since the last posted one. */
    private long admit(Refusal refusal, String address) {
        final long now = clock.getAsLong();
        final Budget nodeBudget = budgets.get(refusal);
        if (refusal != Refusal.MALWARE) {
            return nodeBudget.admit(now);
        }
        final long silenced = malwareBudget(address).admit(now);
        if (silenced == Budget.REFUSED) {
            return Budget.REFUSED;
        }
        final long silencedOnTheNode = nodeBudget.admit(now);
        if (silencedOnTheNode == Budget.REFUSED) {
            nodeBudget.addSilenced(silenced);
            return Budget.REFUSED;
        }
        return silenced + silencedOnTheNode;
    }

    private Budget malwareBudget(String address) {
        final String key = address != null && address.length() > MAX_ADDRESS_LENGTH ? "tooLong" : address;
        synchronized (malwareBudgets) {
            return malwareBudgets.computeIfAbsent(key, k -> new Budget(MALWARE_EVENTS_PER_ADDRESS));
        }
    }

    /** The user of the upload. During an elevation of jahia-sudo, the actor is the real user. */
    private void putUsers(Map<String, Object> properties, HttpServletRequest request) {
        final String user = currentUser.get();
        final Object realUser = request.getAttribute(SUDO_REAL_USER);
        if (realUser instanceof String) {
            put(properties, "actor", (String) realUser);
            put(properties, "effectiveUser", user);
        } else {
            put(properties, "actor", user);
        }
    }

    /** The path without its parameters: a session identifier can follow a ';'. */
    private static String withoutParameters(String uri) {
        final int parameters = uri == null ? -1 : uri.indexOf(';');
        return parameters < 0 ? uri : uri.substring(0, parameters);
    }

    /** Leaves out a missing value, and puts a space in place of each character that can break a line. */
    private static void put(Map<String, Object> properties, String name, String value) {
        if (value != null && !value.isEmpty()) {
            properties.put(name, UNSAFE_CHARACTERS.matcher(value).replaceAll(" "));
        }
    }

    private static String currentUserName() {
        final JahiaUser user = JCRSessionFactory.getInstance().getCurrentUser();
        return user == null ? null : user.getName();
    }

    /** The events of one kind that a node posts in a minute: a client can repeat a refused upload at will. */
    private static final class Budget {
        private static final long REFUSED = -1L;

        private final int limit;
        private long minuteStart = Long.MIN_VALUE;
        private int used;
        private long silenced;

        private Budget(int limit) {
            this.limit = limit;
        }

        /** Returns {@link #REFUSED} when the budget is spent, else the number of events left out since the last posted one. */
        private synchronized long admit(long now) {
            if (minuteStart == Long.MIN_VALUE || now < minuteStart || now - minuteStart >= MINUTE_MILLIS) {
                minuteStart = now;
                used = 0;
            }
            if (used >= limit) {
                silenced++;
                return REFUSED;
            }
            used++;
            final long before = silenced;
            silenced = 0;
            return before;
        }

        /** Adds events that another limit left out, so that the next posted event counts them too. */
        private synchronized void addSilenced(long events) {
            silenced += events;
        }
    }
}
