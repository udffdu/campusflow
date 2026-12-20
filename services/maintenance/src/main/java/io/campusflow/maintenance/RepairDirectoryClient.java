package io.campusflow.maintenance;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

@Component
@Primary
@ConditionalOnProperty(name="m3.integration",havingValue="true")
class RepairDirectoryClient implements CandidateProvider, AssigneeEligibility {
    private final DClient client;
    RepairDirectoryClient(DClient client) { this.client=client; }

    public Page search(UUID actorId,UUID roomId,UUID departmentId,String query,int page,int size) {
        return client.directory("search",Map.of("actorId",actorId,"roomId",roomId,"departmentId",departmentId,
            "query",query,"page",page,"size",size),Page.class);
    }

    public Decision check(Request request) {
        return client.directory("check",request,Decision.class);
    }
}
