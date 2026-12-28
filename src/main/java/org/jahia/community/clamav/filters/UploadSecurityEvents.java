package org.jahia.community.clamav.filters;

import java.util.EnumMap;
import java.util.HashMap;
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

    static final String TOPIC = "org/jahia/community/security/audit/UPLOAD_REFUSED";

    private static final Logger LOGGER = LoggerFactory.getLogger(UploadSecurityEvents.class);
    private static final long MINUTE_MILLIS = 60_000L;
    /** Control and format characters, and the line and paragraph separators of Unicode. */
    private static final Pattern UNSAFE_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Cf}\\u2028\\u2029]");

    private final AtomicReference<EventAdmin> eventAdmin = new AtomicReference<>();
    private final Supplier<String> currentUser;
    private final LongSupplier clock;
    private final Map<Refusal, Budget> budgets = new EnumMap<>(Refusal.class);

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
     * @param signature the name of the malware, or null when there is none
     */
    void uploadRefused(HttpServletRequest request, Refusal refusal, String signature) {
        final EventAdmin admin = eventAdmin.get();
        if (admin == null) {
            return;
        }
        final long silenced = budgets.get(refusal).admit(clock.getAsLong());
        if (silenced < 0) {
            return;
        }
        try {
            final Map<String, Object> properties = new HashMap<>();
            put(properties, "actor", currentUser.get());
            put(properties, "sourceIp", request.getRemoteAddr());
            put(properties, "path", withoutParameters(request.getRequestURI()));
            put(properties, "method", request.getMethod());
            put(properties, "signature", signature);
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
        private final int limit;
        private long minuteStart = Long.MIN_VALUE;
        private int used;
        private long silenced;

        private Budget(int limit) {
            this.limit = limit;
        }

        /** Returns -1 when the budget is spent, else the number of events left out since the last posted one. */
        private synchronized long admit(long now) {
            if (minuteStart == Long.MIN_VALUE || now < minuteStart || now - minuteStart >= MINUTE_MILLIS) {
                minuteStart = now;
                used = 0;
            }
            if (used >= limit) {
                silenced++;
                return -1;
            }
            used++;
            final long before = silenced;
            silenced = 0;
            return before;
        }
    }
}
