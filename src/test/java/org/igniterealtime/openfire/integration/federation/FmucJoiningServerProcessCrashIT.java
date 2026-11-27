package org.igniterealtime.openfire.integration.federation;

import org.junit.jupiter.api.Tag;

/**
 * How FMUC (XEP-0289) recovers when the process of the first server, whose room muc2 joins muc4 on the second,
 * crashes (docker kill, so that Openfire does not shut down, although the operating system still closes its
 * connections), and the server is started again. See {@link BaseFmucRestartIT} for the scenario and the outcomes that
 * each test reports.
 */
@Tag("fmuc")
public class FmucJoiningServerProcessCrashIT extends BaseFmucRestartIT {
    @Override
    protected boolean restartsJoiningServer() {
        return true;
    }

    @Override
    protected Failure failure() {
        return Failure.PROCESS_CRASH;
    }
}
