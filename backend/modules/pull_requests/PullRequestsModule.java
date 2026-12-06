package com.pulse.modules.pull_requests;

import com.pulse.platform.ingest.SeedMapper;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.module.PulseModule;
import io.vertx.ext.web.Router;

import java.util.List;
import java.util.Map;

/**
 * Track 2 pull requests module (task group 10). Its tables are part of the Track 2 data layer
 * ({@code work} module, V200); it seeds them from the prototype's PRs (task 7.2). The PR standard is in
 * {@code calc/work} (task 10.1); {@link PullRequestsRoutes} serves the Team and Person tabs, the PR detail and
 * the standard (task 10.2).
 */
public class PullRequestsModule implements PulseModule
{

    @Override
    public String id()
    {
        return "pull_requests";
    }

    @Override
    public List<SeedMapper> seedMappers()
    {
        return PullRequestSeedMappers.all();
    }

    @Override
    public void routes(Router router, ModuleContext ctx)
    {
        new PullRequestsRoutes(ctx).mount(router);
    }

    /** Disputes and Keep / Remove decisions on PR builds (change tfs-build-attribution-and-pr-cleanup, task 4.2). */
    @Override
    public List<String> auditEvents()
    {
        return List.of(BuildService.DISPUTED, BuildService.DECIDED);
    }

    /** Nobody keeps or removes a build failure on their own pull request. */
    @Override
    public Map<String, String> selfRefusedActions()
    {
        return Map.of(BuildService.DECIDED, "You can't keep or remove a build failure on your own pull request.");
    }

    @Override
    public List<ActionProvider> actionProviders()
    {
        return List.of(new RubberStampActionProvider());
    }
}
