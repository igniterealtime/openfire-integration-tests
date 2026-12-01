package org.igniterealtime.openfire.integration.federation;

import org.junit.jupiter.api.Tag;

/**
 * How FMUC (XEP-0289) recovers when the process of the second server, whose room muc4 is joined by muc2 on the first,
 * crashes (docker kill, so that Openfire does not shut down, although the operating system still closes its
 * connections), and the server is started again. See {@link BaseFmucRestartIT} for the scenario and the outcomes that
 * each test reports.
 */
@Tag("fmuc")
public class FmucJoinedServerProcessCrashIT extends BaseFmucRestartIT {
    @Override
    protected boolean restartsJoiningServer() {
        return false;
    }

    @Override
    protected Failure failure() {
        return Failure.PROCESS_CRASH;
    }
}
