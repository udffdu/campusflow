package io.campusflow.platform;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/repair-directory")
class RepairDirectory {
    private final Access access;
    private final IdentityService identities;
    private final ResourceService resources;
    private final JdbcTemplate db;

    RepairDirectory(Access access,IdentityService identities,ResourceService resources,JdbcTemplate db) {
        this.access=access;
        this.identities=identities;
        this.resources=resources;
        this.db=db;
    }

    private static final String ELIGIBLE="""
        from app_users u where u.active and u.department_id=? and exists(
          select 1 from user_roles r join role_permissions p on r.role_code=p.role_code
          where r.user_id=u.id and p.permission='maintenance.repair')
        """;

    private void check(UUID actorId,UUID roomId,UUID departmentId) {
        if(!access.source().equals("M3")) throw ApiException.denied();
        var actor=identities.get(actorId);
        if(!actor.active() || !actor.permissions().contains("maintenance.dispatch")) throw ApiException.denied();
        access.scope(actor,departmentId);
        var room=resources.get(roomId);
        if(!room.effectiveActive() || !"ROOM".equals(room.type()) || !departmentId.equals(room.departmentId()))
            throw ApiException.denied();
    }

    record Search(UUID actorId,UUID roomId,UUID departmentId,String query,int page,int size) {}
    @PostMapping("/search")
    Map<String,Object> search(@RequestBody Search q) {
        check(q.actorId,q.roomId,q.departmentId);
        if(q.query==null || q.query.length()>200 || q.page<0 || q.page>100000 || q.size<1 || q.size>100)
            throw ApiException.bad("INVALID_PARAMETER","候选人查询参数无效");
        String filter=ELIGIBLE+" and strpos(lower(u.display_name),lower(?))>0";
        long total=db.queryForObject("select count(*) "+filter,Long.class,q.departmentId,q.query);
        var items=db.query("select id,display_name "+filter+" order by display_name,id limit ? offset ?",
            (rs,n)->Map.of("id",rs.getObject("id"),"displayName",rs.getString("display_name"),
                "active",true,"qualification","maintenance.repair","globalScope",false,
                "departmentIds",List.of(q.departmentId)),q.departmentId,q.query,q.size,q.page*q.size);
        return Map.of("items",items,"total",total,"page",q.page,"size",q.size);
    }

    record Match(UUID actorId,UUID assigneeId,UUID roomId,UUID departmentId) {}
    @PostMapping("/check")
    Map<String,Object> eligible(@RequestBody Match q) {
        check(q.actorId,q.roomId,q.departmentId);
        boolean allowed=db.queryForObject("select exists(select 1 "+ELIGIBLE+" and id=?)",
            Boolean.class,q.departmentId,q.assigneeId);
        return Map.of("assigneeId",q.assigneeId,"roomId",q.roomId,"departmentId",q.departmentId,"allowed",allowed);
    }
}
