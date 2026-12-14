package org.jenkinsci.plugins.gwt.jobfinder;

import hudson.Extension;
import hudson.XmlFile;
import hudson.model.Item;
import hudson.model.Saveable;
import hudson.model.listeners.ItemListener;
import hudson.model.listeners.SaveableListener;
import hudson.security.ACL;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.model.ParameterizedJobMixIn.ParameterizedJob;
import org.acegisecurity.context.SecurityContext;
import org.acegisecurity.context.SecurityContextHolder;

public class JobFinderImpersonater {
    private static Logger LOGGER = Logger.getLogger(JobFinderImpersonater.class.getName());

    /**
     * Full names of jobs that have a {@link org.jenkinsci.plugins.gwt.GenericTrigger}, kept so that
     * a token-authenticated request does not have to walk every item in Jenkins to find its
     * candidates. Only names are cached, never job instances: {@code Jenkins.reload()} ("Reload
     * Configuration from Disk") replaces every job object but does not fire the {@link ItemListener}
     * callbacks below, so a cached instance would go stale and get used to schedule a build on a job
     * object Jenkins itself no longer considers current (see JENKINS-76590 / issue #394). Resolving
     * the name against the live Jenkins instance on every lookup means the cache can never return a
     * stale object, and an over-inclusive (e.g. not-yet-evicted) name is harmless: the caller always
     * re-checks the live job's actual current triggers before doing anything with it.
     */
    private static final Set<String> JOBS_WITH_GWT = ConcurrentHashMap.newKeySet();

    @Extension
    public static class JobItemListener extends ItemListener {
        @Override
        public void onLoaded() {
            for (final ParameterizedJob job : doGetAllParameterizedJobs(true)) {
                JobFinderImpersonater.putJob(job);
            }
            LOGGER.info("Loaded " + JOBS_WITH_GWT.size() + " jobs in cache");
        }

        @Override
        public void onUpdated(final Item job) {
            JobFinderImpersonater.putJob(job);
        }

        @Override
        public void onCreated(final Item job) {
            JobFinderImpersonater.putJob(job);
        }

        @Override
        public void onDeleted(final Item job) {
            JobFinderImpersonater.deleteJob(job);
        }

        @Override
        public void onCopied(final Item src, final Item job) {
            JobFinderImpersonater.putJob(job);
        }

        @Override
        public void onLocationChanged(final Item item, final String oldFullName, final String newFullName) {
            JOBS_WITH_GWT.remove(oldFullName);
            JobFinderImpersonater.putJob(item);
        }
    }

    @Extension
    public static class JobItemSaveListener extends SaveableListener {
        @Override
        public void onChange(final Saveable o, final XmlFile file) {
            if (o instanceof ParameterizedJob) {
                final ParameterizedJob<?, ?> job = (ParameterizedJob<?, ?>) o;
                LOGGER.finest("Saving " + job.getFullName());
                JobFinderImpersonater.putJob(job);
            }
        }
    }

    public List<ParameterizedJob> getAllParameterizedJobs(final boolean impersonate) {
        if (LOGGER.isLoggable(Level.FINEST)) {
            LOGGER.finest("There are " + JOBS_WITH_GWT.size() + " jobs in cache:");
            final TreeSet<String> sortedSet = new TreeSet<>(JOBS_WITH_GWT);
            for (final String job : sortedSet) {
                LOGGER.finest("  " + job);
            }
        }
        if (impersonate) {
            LOGGER.log(Level.FINE, "Using the cache");
            return resolveCachedJobs();
        }
        LOGGER.log(
                Level.FINE,
                "Not using the cache because jobs are not retreieved with impersonation SYSTEM. "
                        + "SYSTEM is only impersonated when using a token."
                        + " If SYSTEM is not impersonated, only jobs available for the currently authenticated user is found.");
        return doGetAllParameterizedJobs(impersonate);
    }

    /**
     * Resolves each cached full name against the live Jenkins instance, under SYSTEM, instead of
     * returning a possibly stale cached job instance. A name that no longer resolves (job deleted
     * or renamed since it was cached) is silently skipped.
     */
    private static List<ParameterizedJob> resolveCachedJobs() {
        final List<ParameterizedJob> jobs = new ArrayList<>();
        final SecurityContext orig = ACL.impersonate(ACL.SYSTEM);
        try {
            for (final String fullName : JOBS_WITH_GWT) {
                final ParameterizedJob job = Jenkins.get().getItemByFullName(fullName, ParameterizedJob.class);
                if (job != null) {
                    jobs.add(job);
                }
            }
        } finally {
            SecurityContextHolder.setContext(orig);
        }
        return jobs;
    }

    private static List<ParameterizedJob> doGetAllParameterizedJobs(final boolean impersonate) {
        SecurityContext orig = null;
        try {
            if (impersonate) {
                orig = ACL.impersonate(ACL.SYSTEM);
            }
            return Jenkins.getInstance().getAllItems(ParameterizedJob.class);
        } finally {
            if (impersonate) {
                SecurityContextHolder.setContext(orig);
            }
        }
    }

    private static void putJob(final Item job) {
        if (job instanceof ParameterizedJob) {
            final ParameterizedJob parameterizedJob = (ParameterizedJob) job;
            final boolean hasGenericTrigger =
                    GenericTriggerFinder.findGenericTrigger(parameterizedJob.getTriggers()) != null;
            if (hasGenericTrigger) {
                JOBS_WITH_GWT.add(parameterizedJob.getFullName());
            } else {
                JOBS_WITH_GWT.remove(parameterizedJob.getFullName());
            }
        }
    }

    private static void deleteJob(final Item job) {
        JOBS_WITH_GWT.remove(job.getFullName());
    }
}
