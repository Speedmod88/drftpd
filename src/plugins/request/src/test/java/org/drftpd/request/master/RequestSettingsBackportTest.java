package org.drftpd.request.master;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RequestSettingsBackportTest {
    @Test void creditModeDefaultsToUploadersAndRunnerIsAnExplicitOption() {
        assertEquals(RequestFill.CreditMode.UPLOADERS, RequestSettings.parseFillCredit(null));
        assertEquals(RequestFill.CreditMode.UPLOADERS, RequestSettings.parseFillCredit("invalid"));
        assertEquals(RequestFill.CreditMode.RUNNER, RequestSettings.parseFillCredit("runner"));
    }
    @Test void minimumSizeRejectsInvalidOrOutOfRangeValues() {
        assertEquals(1048576L, RequestSettings.parseFillMinSize(null));
        assertEquals(1048576L, RequestSettings.parseFillMinSize("1MiB"));
        assertEquals(1000000L, RequestSettings.parseFillMinSize("1MB"));
        for (String value : new String[]{"0", "-1", "1.2MB", "not-a-size", "2TiB"})
            assertEquals(1048576L, RequestSettings.parseFillMinSize(value));
    }
}
