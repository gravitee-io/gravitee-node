package io.gravitee.node.license;

import static io.gravitee.node.api.license.License.REFERENCE_ID_PLATFORM;
import static io.gravitee.node.api.license.License.REFERENCE_TYPE_PLATFORM;

import io.gravitee.node.api.configuration.Configuration;
import io.gravitee.node.api.license.*;
import io.gravitee.node.certificates.watch.FileChangeWatcher;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

/**
 * Default {@link LicenseFetcher} implementation that load the license from the environment variable or a file location.
 * The load of the license will be tried in the following order:
 * <ul>
 *     <li>From the {@link #GRAVITEE_LICENSE_KEY} environment variable: if specified, must be base64 encoded</li>
 *     <li>From the {@link #GRAVITEE_LICENSE_PROPERTY} environment variable: if specified, must correspond to a path to the license key file</li>
 *     <li>From the gravitee home: search for {@link #GRAVITEE_HOME_PROPERTY}/license/license.key file</li>
 * </ul>
 *
 * @author Jeoffrey HAEYAERT (jeoffrey.haeyaert at graviteesource.com)
 * @author GraviteeSource Team
 */
@Slf4j
@RequiredArgsConstructor
public class DefaultLicenseFetcher implements LicenseFetcher {

    static final String GRAVITEE_HOME_PROPERTY = "gravitee.home";
    static final String GRAVITEE_LICENSE_KEY = "license.key";
    static final String GRAVITEE_LICENSE_PROPERTY = "gravitee.license";

    private final Configuration configuration;
    private final LicenseFactory licenseFactory;
    private Consumer<License> onChange;
    private FileChangeWatcher.Registration licenseWatch;
    private volatile Instant lastFetchStartedAt;

    @Override
    public License fetch() throws InvalidLicenseException, MalformedLicenseException {
        lastFetchStartedAt = Instant.now();
        try {
            return readLicense();
        } catch (IOException e) {
            log.info("No license file found. Some plugins may be disabled");
            return null;
        }
    }

    @Override
    public void startWatch(Consumer<License> onChange) {
        this.onChange = onChange;
        startLicenseWatcher();
    }

    @Override
    public void stopWatch() {
        if (licenseWatch != null) {
            licenseWatch.close();
            licenseWatch = null;
        }
    }

    private License readLicense() throws InvalidLicenseException, MalformedLicenseException, IOException {
        final String licenseKey = configuration.getProperty(GRAVITEE_LICENSE_KEY);

        if (StringUtils.hasLength(licenseKey)) {
            return licenseFactory.create(REFERENCE_TYPE_PLATFORM, REFERENCE_ID_PLATFORM, Base64.getDecoder().decode(licenseKey));
        }

        final String licenseFile = getLicenseFile();
        return licenseFactory.create(REFERENCE_TYPE_PLATFORM, REFERENCE_ID_PLATFORM, Files.readAllBytes(Paths.get(licenseFile)));
    }

    /**
     * Reads the license after a file change. A file that exists but cannot be read is a failure, so that the watcher keeps
     * the current license and retries, instead of a missing license.
     */
    private License reloadLicense() throws InvalidLicenseException, MalformedLicenseException, IOException {
        lastFetchStartedAt = Instant.now();
        try {
            return readLicense();
        } catch (NoSuchFileException e) {
            log.info("No license file found. Some plugins may be disabled");
            return null;
        }
    }

    private String getLicenseFile() {
        String licenseFile = System.getProperty(GRAVITEE_LICENSE_PROPERTY);

        if (licenseFile == null || licenseFile.isEmpty()) {
            licenseFile = System.getProperty(GRAVITEE_HOME_PROPERTY) + File.separator + "license" + File.separator + GRAVITEE_LICENSE_KEY;
        }

        return licenseFile;
    }

    private void startLicenseWatcher() {
        String licenseKey = configuration.getProperty(GRAVITEE_LICENSE_KEY);
        if (!StringUtils.hasLength(licenseKey)) {
            Path licenseFile = Paths.get(getLicenseFile()).toAbsolutePath();
            // A license that cannot be read or is invalid keeps the current one: the watcher retries later.
            // Without a prior fetch, nothing was loaded: any existing file is then reloaded.
            Instant loadStartedAt = lastFetchStartedAt != null ? lastFetchStartedAt : Instant.EPOCH;
            licenseWatch =
                FileChangeWatcher
                    .shared()
                    .watch(
                        "license",
                        List.of(licenseFile.getParent()),
                        () -> List.of(licenseFile),
                        loadStartedAt,
                        () -> onChange.accept(reloadLicense())
                    );
        }
    }
}
