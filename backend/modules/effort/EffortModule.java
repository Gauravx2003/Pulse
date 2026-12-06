package com.pulse.modules.effort;

import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.JobSpec;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.module.PulseModule;
import io.vertx.ext.web.Router;

import java.util.List;

/**
 * Track 2 effort and extra-mile module (task group 11). Its table {@code extra_items} is part of the
 * Track 2 data layer ({@code work} module, V200); it seeds the prototype's extra-mile items in
 * {@code seed/S240__demo_extra_items.sql} (task 7.2). The formulas are in {@code calc/work} (task 11.1);
 * {@link EffortRoutes} confirms and rejects items (task 11.2).
 */
public class EffortModule implements PulseModule
{

    @Override
    public String id()
    {
        return "effort";
    }

    @Override
    public void routes(Router router, ModuleContext ctx)
    {
        new EffortRoutes(ctx).mount(router);
    }

    /**
     * Saves detected mid-sprint additions, takeovers and help as pending items (change culture-data-coverage,
     * task 3.2): hourly at :35, after the :20 hygiene pass, and after each successful Jira and TFS sync.
     */
    @Override
    public List<JobSpec> jobs()
    {
        return List.of(JobSpec.of(ExtraDetection.JOB, "35 * * * *",
                        "Saves detected mid-sprint work, takeovers and help as extra-mile items awaiting a manager",
                        ctx -> new ExtraDetection(ctx).run())
                .alsoAfterSync("jira", "tfs"));
    }

    @Override
    public List<ActionProvider> actionProviders()
    {
        return EffortActionProvider.all();
    }
}
