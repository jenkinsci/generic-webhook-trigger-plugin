package org.jenkinsci.plugins.gwt;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.FreeStyleProject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Exercises the real HTTP endpoint on an actual Jenkins instance, instead of mocking {@link
 * org.kohsuke.stapler.StaplerRequest2}, to prove the mitigation also holds at the network boundary.
 */
@WithJenkins
class GenericWebHookRequestReceiverRealRequestTest {

    @Test
    void oversizedDeclaredContentLengthIsRejectedWithoutReadingTheBody(final JenkinsRule j) throws Exception {
        final long tooLarge = GenericWebHookRequestReceiver.MAX_REQUEST_BODY_BYTES + 1;
        final URL url = new URL(j.getURL(), "generic-webhook-trigger/invoke");

        try (Socket socket = new Socket(url.getHost(), url.getPort())) {
            final String request =
                    """
                    POST %s HTTP/1.1\r
                    Host: %s\r
                    Content-Type: application/json\r
                    Content-Length: %d\r
                    Connection: close\r
                    \r
                    """
                            .formatted(url.getPath(), url.getHost(), tooLarge);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            // Intentionally never writing the declared body: a real attacker relying on this bypass
            // would not need to either, which is exactly what this test demonstrates.
            final BufferedReader reader =
                    new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            final String statusLine = reader.readLine();

            assertThat(statusLine).contains(" 413 ");
        }
    }

    @Test
    void oversizedActualBodyIsRejectedEvenWithoutADeclaredContentLength(final JenkinsRule j) throws Exception {
        final long tooLarge = GenericWebHookRequestReceiver.MAX_REQUEST_BODY_BYTES + 10;
        final URL url = new URL(j.getURL(), "generic-webhook-trigger/invoke");

        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        // Forces chunked transfer-encoding, i.e. no Content-Length header is sent.
        connection.setChunkedStreamingMode(8192);

        final byte[] chunk = new byte[8192];
        Arrays.fill(chunk, (byte) 'a');
        try (OutputStream out = connection.getOutputStream()) {
            long remaining = tooLarge;
            while (remaining > 0) {
                final int toWrite = (int) Math.min(chunk.length, remaining);
                out.write(chunk, 0, toWrite);
                remaining -= toWrite;
            }
        }

        assertThat(connection.getResponseCode()).isEqualTo(413);
    }

    @Test
    void lowerCaseBearerSchemeStillAuthenticates(final JenkinsRule j) throws Exception {
        // Issue #395: a request authenticated with a lower-cased "bearer" auth-scheme token
        // (RFC 7235 section 2.1 makes it case-insensitive; some clients and proxies send it
        // lower-cased) used to be rejected with "No token was supplied" at this exact network
        // boundary, even though a token was in fact given.
        final FreeStyleProject project = j.createFreeStyleProject("repro");
        final GenericTrigger genericTrigger = new GenericTrigger(null, null, null);
        genericTrigger.setToken("secrettoken");
        project.addTrigger(genericTrigger);
        genericTrigger.start(project, true);
        project.save();

        final URL url = new URL(j.getURL(), "generic-webhook-trigger/invoke");
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Authorization", "bearer secrettoken");
        try (OutputStream out = connection.getOutputStream()) {
            out.write("{}".getBytes(StandardCharsets.UTF_8));
        }

        assertThat(connection.getResponseCode()).isEqualTo(200);
    }
}
