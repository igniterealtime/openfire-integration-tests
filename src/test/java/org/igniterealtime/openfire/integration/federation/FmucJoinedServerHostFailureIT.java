package org.igniterealtime.openfire.integration.federation;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * How FMUC (XEP-0289) recovers when the host of the second server, whose room muc4 is joined by muc2 on the first,
 * fails: the link between the servers goes silent (nothing gets through, nothing is closed), the second server's
 * process is killed and started again, and only then does the link come back. See {@link BaseFmucRestartIT} for the
 * scenario and the outcomes that each test reports.
 */
@Tag("fmuc")
public class FmucJoinedServerHostFailureIT extends BaseFmucRestartIT {
    @Override
    protected boolean restartsJoiningServer() {
        return false;
    }

    @Override
    protected Failure failure() {
        return Failure.HOST_FAILURE;
    }

    /**
     * Not an outcome of a host failure: nothing from the failed host reaches the survivor's server while it is down, and
     * the only thing in Openfire that notices a silent server-to-server connection is its idle timeout (30 minutes by
     * default), so no server could show the leave within the test.
     */
    @Test
    @Disabled("Nothing reaches the survivor's server while the host is down; Openfire's only detector is the 30-minute idle timeout.")
    @Override
    void survivorSeesOccupantsOfDownServerLeaveWhileItIsDown() {
    }
}
