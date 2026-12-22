/*
 * This file is part of Imagey.
 *
 * Imagey is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Imagey is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Imagey.  If not, see <http://www.gnu.org/licenses/>.
 */
package cloud.imagey.domain.federation;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import cloud.imagey.domain.user.DomainName;
import cloud.imagey.infrastructure.federation.TrustedProxies;

/**
 * Federation settings (ADR 0013). While {@code federation.enabled} is {@code false} (the default)
 * the server behaves exactly like a stand-alone one: guest tokens are not accepted and no
 * cross-origin guest CORS headers are sent. The defaults live in the annotations, not in the main
 * {@code microprofile-config.properties}, because a value there would compete with the one of the
 * test configuration.
 */
@ApplicationScoped
public class FederationSettings {

    private static final int HTTP_PORT = 80;
    private static final int HTTPS_PORT = 443;
    private static final String KEY_MAX_AGE = "3600";
    private static final String CACHE_CEILING = "3600";
    private static final String CACHE_MIN = "60";
    private static final String CACHE_NEGATIVE = "30";
    private static final String REFETCH_COOLDOWN = "60";
    private static final String NEW_DOMAINS_PER_MINUTE = "30";
    private static final String NEW_DOMAINS_PER_MINUTE_AND_CLIENT = "5";
    private static final String SESSIONS_PER_MINUTE = "30";
    private static final String GUEST_SESSION_TTL = "PT15M";
    private static final String GUEST_MAX_UPLOAD_BYTES = "26214400";
    private static final String GUEST_MAX_DOCUMENTS = "500";

    @Inject
    @ConfigProperty(name = "federation.enabled", defaultValue = "false")
    private boolean enabled;

    // How long a foreign server may cache the key of this one (Cache-Control: max-age)
    @Inject
    @ConfigProperty(name = "federation.key.max-age", defaultValue = KEY_MAX_AGE)
    private long keyMaxAge = Long.parseLong(KEY_MAX_AGE);

    @Inject
    @ConfigProperty(name = "federation.key-cache.ceiling", defaultValue = CACHE_CEILING)
    private long cacheCeiling = Long.parseLong(CACHE_CEILING);

    @Inject
    @ConfigProperty(name = "federation.key-cache.min", defaultValue = CACHE_MIN)
    private long cacheMin = Long.parseLong(CACHE_MIN);

    @Inject
    @ConfigProperty(name = "federation.key-cache.negative", defaultValue = CACHE_NEGATIVE)
    private long cacheNegative = Long.parseLong(CACHE_NEGATIVE);

    @Inject
    @ConfigProperty(name = "federation.key-cache.refetch-cooldown", defaultValue = REFETCH_COOLDOWN)
    private long refetchCooldown = Long.parseLong(REFETCH_COOLDOWN);

    @Inject
    @ConfigProperty(name = "federation.key-fetch.new-domains-per-minute", defaultValue = NEW_DOMAINS_PER_MINUTE)
    private int newDomainsPerMinute = Integer.parseInt(NEW_DOMAINS_PER_MINUTE);

    // Of these, the most that one client address may cause
    @Inject
    @ConfigProperty(name = "federation.key-fetch.new-domains-per-minute-and-client", defaultValue = NEW_DOMAINS_PER_MINUTE_AND_CLIENT)
    private int newDomainsPerMinuteAndClient = Integer.parseInt(NEW_DOMAINS_PER_MINUTE_AND_CLIENT);

    // The most POST /users/federation/sessions per minute and client address
    @Inject
    @ConfigProperty(name = "federation.sessions.per-minute", defaultValue = SESSIONS_PER_MINUTE)
    private int sessionsPerMinute = Integer.parseInt(SESSIONS_PER_MINUTE);

    // How long a guest token is valid (ISO-8601 duration); only the end-to-end test shortens it, so that
    // the renewal during polling really happens
    @Inject
    @ConfigProperty(name = "federation.guest-session.ttl", defaultValue = GUEST_SESSION_TTL)
    private String guestSessionTtl = GUEST_SESSION_TTL;
    private Duration guestSessionLifetime = Duration.parse(GUEST_SESSION_TTL);

    // F10: what a guest may store on this server: the size of one attached document with its files,
    // and the number of documents in its tree (25 MiB and 500 unless configured)
    @Inject
    @ConfigProperty(name = "federation.guest.max-upload-bytes", defaultValue = GUEST_MAX_UPLOAD_BYTES)
    private long guestMaxUploadBytes = Long.parseLong(GUEST_MAX_UPLOAD_BYTES);

    @Inject
    @ConfigProperty(name = "federation.guest.max-documents", defaultValue = GUEST_MAX_DOCUMENTS)
    private int guestMaxDocuments = Integer.parseInt(GUEST_MAX_DOCUMENTS);

    // Reverse proxies (addresses or CIDR ranges) whose X-Forwarded-For is believed, besides loopback
    @Inject
    @ConfigProperty(name = "federation.trusted-proxies", defaultValue = "")
    private String trustedProxies = "";
    private TrustedProxies proxies = new TrustedProxies(List.of());

    @Inject
    @ConfigProperty(name = "secure-doc.urls")
    private List<DomainName> urls = List.of();

    // computed on first use: the urls do not change while the server runs
    private volatile Set<String> ownDomains;

    public FederationSettings() {
    }

    public FederationSettings(boolean enabled) {
        this.enabled = enabled;
    }

    public FederationSettings(boolean enabled, List<DomainName> urls) {
        this.enabled = enabled;
        this.urls = urls;
    }

    public boolean enabled() {
        return enabled;
    }

    public Duration keyMaxAge() {
        return Duration.ofSeconds(keyMaxAge);
    }

    /** The upper bound of the time a foreign key is cached, whatever the foreign server asks for. */
    public Duration keyCacheCeiling() {
        return Duration.ofSeconds(cacheCeiling);
    }

    public Duration keyCacheMin() {
        return Duration.ofSeconds(cacheMin);
    }

    /** How long a failed fetch is remembered, so that an unreachable server is not asked again at once. */
    public Duration keyCacheNegative() {
        return Duration.ofSeconds(cacheNegative);
    }

    /** The least time between two fetches for one domain that are caused by an unknown key. */
    public Duration keyRefetchCooldown() {
        return Duration.ofSeconds(refetchCooldown);
    }

    /** The most fetches per minute for domains that were never seen before (all callers together). */
    public int newDomainsPerMinute() {
        return newDomainsPerMinute;
    }

    /** The most of these fetches that one client address may cause, so that it cannot use up the budget. */
    public int newDomainsPerMinuteAndClient() {
        return newDomainsPerMinuteAndClient;
    }

    /** The most bytes (document and files together) a guest may attach in one upload. */
    public long guestMaxUploadBytes() {
        return guestMaxUploadBytes;
    }

    /** The most documents a guest may have in its tree on this server. */
    public int guestMaxDocuments() {
        return guestMaxDocuments;
    }

    /** The lifetime of a guest token (ADR 0013 decision 4: 15 minutes unless configured). */
    public Duration guestSessionTtl() {
        return guestSessionLifetime;
    }

    // A wrong value stops the server at startup instead of failing every guest login later: a text that
    // is no ISO-8601 duration, or one that is not positive (the tokens would expire at once and the
    // clients renew them in a loop). The same goes for a proxy that is no address
    // and for an own url that names no server. The bean itself is created lazily, so the start of the application
    // creates it (and so runs this) through the observer below.
    void onStartup(@Observes @Initialized(ApplicationScoped.class) Object event) {
        validate();
    }

    @PostConstruct
    void validate() {
        try {
            guestSessionLifetime = Duration.parse(guestSessionTtl);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("federation.guest-session.ttl is no ISO-8601 duration (e.g. PT15M): " + guestSessionTtl, e);
        }
        if (guestSessionLifetime.isZero() || guestSessionLifetime.isNegative()) {
            throw new IllegalStateException("federation.guest-session.ttl must be positive: " + guestSessionTtl);
        }
        if (enabled && urls.stream().anyMatch(url -> domainOf(url).isEmpty())) {
            throw new IllegalStateException("secure-doc.urls must be URLs like https://imagey.cloud to federate");
        }
        try {
            proxies = new TrustedProxies(Arrays.asList(trustedProxies.split(",")));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("federation.trusted-proxies must be IP addresses or CIDR ranges: " + trustedProxies, e);
        }
    }

    /** The proxies in front of this server ({@code federation.trusted-proxies}). */
    public TrustedProxies trustedProxies() {
        return proxies;
    }

    /** The most session requests per minute one client address may make. */
    public int sessionsPerMinute() {
        return sessionsPerMinute;
    }

    /**
     * The {@code host[:port]} (lower case) of a URL such as an origin, as assertions name a server: without the
     * default port. Empty if it names no server, as the {@code Origin} of a request may be anything.
     */
    private static Optional<String> domainOf(DomainName url) {
        try {
            URI uri = new URI(url.value());
            if (uri.getHost() == null) {
                return Optional.empty();
            }
            boolean defaultPort = uri.getPort() < 0 || uri.getPort() == ("http".equals(uri.getScheme()) ? HTTP_PORT : HTTPS_PORT);
            return Optional.of((uri.getHost() + (defaultPort ? "" : ":" + uri.getPort())).toLowerCase(Locale.ROOT));
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
    }

    /** The domain of {@code url}, if it is one of the {@link #ownDomains}. */
    public Optional<String> ownDomain(DomainName url) {
        return domainOf(url).filter(ownDomains()::contains);
    }

    /**
     * The domains ({@code host[:port]}, lower case) this deployment is reached under: the hosts of
     * {@code secure-doc.urls}. One deployment serves all of them with the same identity.
     */
    public Set<String> ownDomains() {
        Set<String> cached = ownDomains;
        if (cached != null) {
            return cached;
        }
        Set<String> domains = new HashSet<>();
        for (DomainName url : urls) {
            domainOf(url).ifPresent(domains::add);
        }
        ownDomains = Set.copyOf(domains);
        return ownDomains;
    }
}
