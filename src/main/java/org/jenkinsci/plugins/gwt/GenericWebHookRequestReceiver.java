package org.jenkinsci.plugins.gwt;

import static com.google.common.base.Charsets.UTF_8;
import static java.util.logging.Level.FINE;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.SEVERE;
import static java.util.logging.Level.WARNING;
import static org.jenkinsci.plugins.gwt.GenericResponse.jsonResponse;
import static org.kohsuke.stapler.HttpResponses.ok;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import hudson.Extension;
import hudson.model.UnprotectedRootAction;
import hudson.security.csrf.CrumbExclusion;
import hudson.util.HttpResponses;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.util.SystemProperties;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.input.BoundedInputStream;
import org.jenkinsci.plugins.gwt.jobfinder.JobFinder;
import org.jenkinsci.plugins.gwt.whitelist.WhitelistException;
import org.jenkinsci.plugins.gwt.whitelist.WhitelistVerifier;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.StaplerRequest2;

@Extension
public class GenericWebHookRequestReceiver extends CrumbExclusion implements UnprotectedRootAction {

    private static final String TOKEN_PARAM = "token";
    private static final String BEARER_PREFIX = "Bearer ";

    /** A value of -1 will make sure the quiet period of the job will be used. */
    private static final int RESPECT_JOBS_QUIET_PERIOD = -1;

    private static Gson GSON = new GsonBuilder() //
            .setPrettyPrinting() //
            .create();
    private static final String FORM_URLENCODED = "application/x-www-form-urlencoded";

    private static final String NO_JOBS_MSG =
            "Did not find any jobs with " + GenericTrigger.class.getSimpleName() + " configured!\n";
    private static final String NO_JOBS_HOW_TO_USE_TOKEN =
            "If you are using a token, you need to pass it like ...trigger/invoke?token=TOKENHERE\n";
    private static final String NO_JOBS_HOW_TO_AUTH =
            "If you are not using a token, you need to authenticate like http://user:passsword@example.org/generic-webhook...\n";
    private static final String NO_JOBS_MSG_TOKEN = "A token was supplied.\n";
    private static final String NO_JOBS_MSG_NO_TOKEN = "No token was supplied.\n";
    private static final String URL_NAME = "generic-webhook-trigger";
    private static final Logger LOGGER = Logger.getLogger(GenericWebHookRequestReceiver.class.getName());

    /** Can be overridden with the system property named by {@link #MAX_REQUEST_BODY_BYTES_PROPERTY}. */
    private static final long DEFAULT_MAX_REQUEST_BODY_BYTES = 10L * 1024 * 1024;

    private static final String MAX_REQUEST_BODY_BYTES_PROPERTY =
            GenericWebHookRequestReceiver.class.getName() + ".maxRequestBodyBytes";

    @VisibleForTesting
    static final long MAX_REQUEST_BODY_BYTES =
            SystemProperties.getLong(MAX_REQUEST_BODY_BYTES_PROPERTY, DEFAULT_MAX_REQUEST_BODY_BYTES);

    public HttpResponse doInvoke(final StaplerRequest2 request) {
        if (request.getMethod().equals("OPTIONS")) {
            LOGGER.log(INFO, "Ignoring OPTIONS");
            return HttpResponses.ok();
        }

        final long declaredContentLength = request.getContentLengthLong();
        if (declaredContentLength > MAX_REQUEST_BODY_BYTES) {
            LOGGER.log(
                    WARNING,
                    "Rejecting request from "
                            + request.getRemoteHost()
                            + " with Content-Length "
                            + declaredContentLength
                            + " exceeding the maximum allowed size of "
                            + MAX_REQUEST_BODY_BYTES
                            + " bytes.");
            return jsonResponse(
                    413, "Request body exceeds the maximum allowed size of " + MAX_REQUEST_BODY_BYTES + " bytes.");
        }

        String postContent = null;
        Map<String, String[]> parameterMap = null;
        Map<String, List<String>> headers = null;

        try {
            headers = this.getHeaders(request);
            parameterMap = request.getParameterMap();

            postContent = this.getPostContentAsJson(request);
        } catch (final RequestBodyTooLargeException e) {
            LOGGER.log(WARNING, e.getMessage());
            return jsonResponse(413, e.getMessage());
        } catch (final IOException e) {
            LOGGER.log(SEVERE, "", e);
            return jsonResponse(500, "Unable to read inputstream: " + e.getMessage());
        }

        try {
            WhitelistVerifier.verifyWhitelist(request.getRemoteAddr(), headers, postContent);
        } catch (final WhitelistException e) {
            return jsonResponse(
                    403,
                    "Sender, "
                            + request.getRemoteHost()
                            + ", with headers "
                            + headers
                            + " did not pass whitelist.\n"
                            + e.getMessage());
        }

        final String givenToken = this.getGivenToken(headers, parameterMap);
        return this.doInvoke(headers, parameterMap, postContent, givenToken);
    }

    private String getPostContentAsJson(final StaplerRequest2 request) throws IOException {
        final String contentType = request.getContentType();
        if (contentType != null && contentType.contains(FORM_URLENCODED)) {
            final Map<String, String[]> data = new HashMap<>(request.getParameterMap());
            if (data.containsKey(TOKEN_PARAM)) {
                data.remove(TOKEN_PARAM);
            }
            return GSON.toJson(data);
        }
        final ServletInputStream inputStream = request.getInputStream();
        final BoundedInputStream boundedInputStream = BoundedInputStream.builder()
                .setInputStream(inputStream)
                .setMaxCount(MAX_REQUEST_BODY_BYTES + 1)
                .get();
        final String content = IOUtils.toString(boundedInputStream, UTF_8.name());
        if (boundedInputStream.getCount() > MAX_REQUEST_BODY_BYTES) {
            throw new RequestBodyTooLargeException(
                    "Request body exceeds the maximum allowed size of " + MAX_REQUEST_BODY_BYTES + " bytes.");
        }
        return content;
    }

    /** Thrown when the request body stream delivers more bytes than {@link #MAX_REQUEST_BODY_BYTES} allows. */
    private static final class RequestBodyTooLargeException extends IOException {
        RequestBodyTooLargeException(final String message) {
            super(message);
        }
    }

    @VisibleForTesting
    String getGivenToken(final Map<String, List<String>> headers, final Map<String, String[]> parameterMap) {
        if (parameterMap.containsKey(TOKEN_PARAM)) {
            return parameterMap.get(TOKEN_PARAM)[0];
        }
        if (headers.containsKey(TOKEN_PARAM)) {
            return headers.get(TOKEN_PARAM).get(0);
        }
        if (headers.containsKey("authorization")) {
            for (final String candidateValue : headers.get("authorization")) {
                // The "Bearer" auth-scheme token is case-insensitive per RFC 7235 section 2.1;
                // some clients and proxies send it lower-cased.
                if (candidateValue.length() >= BEARER_PREFIX.length()
                        && candidateValue.substring(0, BEARER_PREFIX.length()).equalsIgnoreCase(BEARER_PREFIX)) {
                    return candidateValue.substring(BEARER_PREFIX.length());
                }
            }
        }
        if (headers.containsKey("x-gitlab-token")) {
            return headers.get("x-gitlab-token").get(0);
        }
        return null;
    }

    @VisibleForTesting
    int getGivenQuietPeriod(final Map<String, List<String>> headers, final Map<String, String[]> parameterMap) {
        if (parameterMap.containsKey("jobQuietPeriod")) {
            try {
                return Integer.parseInt(parameterMap.get("jobQuietPeriod")[0]);
            } catch (final Exception e) {
                return RESPECT_JOBS_QUIET_PERIOD;
            }
        }
        if (headers.containsKey("jobQuietPeriod")) {
            try {
                return Integer.parseInt(headers.get("jobQuietPeriod").get(0));
            } catch (final Exception e) {
                return RESPECT_JOBS_QUIET_PERIOD;
            }
        }

        /** A value of -1 will make sure the quiet period of the job will be used. */
        return RESPECT_JOBS_QUIET_PERIOD;
    }

    @VisibleForTesting
    Map<String, List<String>> getHeaders(final StaplerRequest2 request) {
        final Map<String, List<String>> headers = new HashMap<>();
        final Enumeration<String> headersEnumeration = request.getHeaderNames();
        while (headersEnumeration.hasMoreElements()) {
            final String headerName = headersEnumeration.nextElement();
            headers.put(headerName.toLowerCase(), Collections.list(request.getHeaders(headerName)));
        }
        return headers;
    }

    @VisibleForTesting
    HttpResponse doInvoke(
            final Map<String, List<String>> headers,
            final Map<String, String[]> parameterMap,
            final String postContent,
            final String givenToken) {

        final List<FoundJob> foundJobs = JobFinder.findAllJobsWithTrigger(givenToken);
        final Map<String, Object> triggerResultsMap = new HashMap<>();
        boolean allSilent = true;
        boolean errors = false;
        for (final FoundJob foundJob : foundJobs) {
            try {
                LOGGER.log(FINE, "Triggering " + foundJob.getFullName());
                LOGGER.log(FINE, " with:\n\n" + postContent + "\n\n");
                final GenericTrigger genericTrigger = foundJob.getGenericTrigger();

                int quietPeriod = RESPECT_JOBS_QUIET_PERIOD;
                if (genericTrigger.getOverrideQuietPeriod()) {
                    quietPeriod = this.getGivenQuietPeriod(headers, parameterMap);
                }

                final GenericTriggerResults triggerResults =
                        genericTrigger.trigger(headers, parameterMap, postContent, quietPeriod);
                if (!genericTrigger.isSilentResponse()) {
                    allSilent = false;
                    triggerResultsMap.put(foundJob.getFullName(), triggerResults);
                }
            } catch (final Throwable t) {
                LOGGER.log(SEVERE, foundJob.getFullName(), t);
                final String msg = this.createMessageFromException(t);
                triggerResultsMap.put(foundJob.getFullName(), msg);
                errors = true;
            }
        }
        if (allSilent && foundJobs.size() > 0) {
            return ok();
        }
        if (errors) {
            return jsonResponse(500, "There were errors when triggering jobs.", triggerResultsMap);
        } else {
            if (foundJobs.isEmpty()) {
                final String msg = construct404Message(givenToken);
                LOGGER.log(Level.FINE, msg);
                return jsonResponse(404, msg);
            } else {
                return jsonResponse(200, "Triggered jobs.", triggerResultsMap);
            }
        }
    }

    static String construct404Message(final String givenToken) {
        String msg = NO_JOBS_MSG;
        final boolean noTokenGiven = Strings.isNullOrEmpty(givenToken);
        if (noTokenGiven) {
            msg += NO_JOBS_MSG_NO_TOKEN;
            msg += NO_JOBS_HOW_TO_USE_TOKEN;
            msg += NO_JOBS_HOW_TO_AUTH;
        } else {
            msg += NO_JOBS_MSG_TOKEN;
        }
        return msg;
    }

    String createMessageFromException(final Throwable t) {
        String stacktraceInfo = "";
        if (t.getStackTrace().length > 0) {
            stacktraceInfo =
                    "Thrown in: " + t.getStackTrace()[0].getClassName() + ":" + t.getStackTrace()[0].getLineNumber();
        }
        final String msg = "Exception occurred ("
                + t.getClass()
                + ": "
                + t.getMessage()
                + "), full stack trace in Jenkins server log. "
                + stacktraceInfo;
        return msg;
    }

    @Override
    public String getIconFileName() {
        return null;
    }

    @Override
    public String getDisplayName() {
        return null;
    }

    @Override
    public String getUrlName() {
        return URL_NAME;
    }

    @Override
    public boolean process(
            final HttpServletRequest request, final HttpServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        final String pathInfo = request.getPathInfo();
        if (pathInfo != null && pathInfo.startsWith("/" + URL_NAME + "/")) {
            chain.doFilter(request, response);
            return true;
        }
        return false;
    }
}
