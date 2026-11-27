package org.igniterealtime.openfire.integration.federation;

import org.junit.jupiter.api.Tag;

/**
 * How FMUC (XEP-0289) recovers when the first server, whose room muc2 joins muc4 on the second, is stopped (docker
 * stop, so that Openfire shuts down) and started again. See {@link BaseFmucRestartIT} for the scenario and the outcomes
 * that each test reports.
 */
@Tag("fmuc")
public class FmucJoiningServerRestartIT extends BaseFmucRestartIT {
    @Override
    protected boolean restartsJoiningServer() {
        return true;
    }

    @Override
    protected Failure failure() {
        return Failure.STOP;
    }
}
