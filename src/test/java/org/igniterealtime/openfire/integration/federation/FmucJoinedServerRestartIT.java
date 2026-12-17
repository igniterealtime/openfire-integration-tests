package org.igniterealtime.openfire.integration.federation;

import org.junit.jupiter.api.Tag;

/**
 * How FMUC (XEP-0289) recovers when the second server, whose room muc4 is joined by muc2 on the first, is stopped
 * (docker stop, so that Openfire shuts down) and started again. See {@link BaseFmucRestartIT} for the scenario and the
 * outcomes that each test reports.
 */
@Tag("fmuc")
public class FmucJoinedServerRestartIT extends BaseFmucRestartIT {
    @Override
    protected boolean restartsJoiningServer() {
        return false;
    }

    @Override
    protected Failure failure() {
        return Failure.STOP;
    }
}
