package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;

import org.junit.Test;

/**
 * A release build must reach the reporting service: without its address the app shows abuse
 * reports and direct feedback as unavailable. The build itself refuses a release without
 * -PmeshPartyReportUrl (checkReleaseReportUrl in app/build.gradle); this checks that the
 * address which reached the app is one the app accepts.
 */
public class ReportServiceConfigTest {
    @Test
    public void aReleaseBuildCanSendReportsAndFeedback() {
        assumeFalse("a debug build may leave the reporting service out", BuildConfig.DEBUG);
        assertTrue("abuse reports", AbuseReports.isConfigured());
        assertTrue("direct feedback", FeedbackClient.isConfigured());
    }
}
