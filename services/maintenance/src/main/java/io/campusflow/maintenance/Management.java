package io.campusflow.maintenance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@Service
public class Management {
    private final JdbcTemplate db; private final WorkOrderHistory history;
    private final EvaluationView evaluations;
    private final EscalationView escalations;
    public Management(JdbcTemplate db, WorkOrderHistory history, EvaluationView evaluations, EscalationView escalations) {
        this.db=db; this.history=history; this.evaluations=evaluations; this.escalations=escalations;
    }
    private String scope(DClient.Actor actor,List<Object> args) {
        if(actor.admin()) return "true"; // ADMIN still requires D allowed=true for maintenance.read.scope.
        args.add(actor.departmentId()); return "department_id=?";
    }
    private Map<String,Object> row(java.sql.ResultSet rs,int n) throws java.sql.SQLException {
        var result=new LinkedHashMap<String,Object>();
        result.put("id",rs.getObject("id"));result.put("roomId",rs.getObject("room_id"));
        result.put("faultType",rs.getString("fault_type"));result.put("description",rs.getString("description"));
        result.put("status",rs.getString("status"));result.put("createdAt",rs.getTimestamp("created_at").toInstant());
        result.put("assigneeId",rs.getObject("assignee_id"));result.put("dispatcherId",rs.getObject("dispatcher_id"));result.put("assignedAt",rs.getTimestamp("assigned_at")==null?null:rs.getTimestamp("assigned_at").toInstant());result.put("version",rs.getLong("version"));result.put("updatedAt",rs.getTimestamp("updated_at").toInstant());
        return result;
    }
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> list(DClient.Actor actor,int page,int size,String status) {
        if(page<0||page>100000||size<1||size>100) throw new Failure(400,"INVALID_PAGE");
        if(status!=null&&!Set.of("PENDING_DISPATCH","ASSIGNED","IN_PROGRESS","PENDING_ACCEPTANCE","COMPLETED").contains(status)) throw new Failure(400,"INVALID_STATUS");
        List<Object> args=new ArrayList<>();String where=scope(actor,args);
        if(status!=null){where+=" and status=?";args.add(status);}
        long total=db.queryForObject("select count(*) from work_orders where "+where,Long.class,args.toArray());
        args.add(size);args.add((long)page*size);
        var items=db.query("select id,room_id,fault_type,left(description,120) as description,status,created_at,assignee_id,dispatcher_id,assigned_at,updated_at,version from work_orders where "+where+" order by created_at desc,id desc limit ? offset ?",this::row,args.toArray());
        if (actor.canDispatch()) escalations.annotate(items, false);
        return Map.of("items",items,"page",page,"size",size,"total",total);
    }
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> readDetail(DClient.Actor actor,UUID id) {
        var order = detail(actor, id);
        if (actor.canDispatch()) escalations.annotate(List.of(order), true);
        return order;
    }

    // Dispatch receipts and the history endpoint keep their existing projections.
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> detail(DClient.Actor actor,UUID id) {
        List<Object> args=new ArrayList<>();String where=scope(actor,args);args.add(id);
        var rows=db.query("select id,room_id,fault_type,description,status,created_at,assignee_id,dispatcher_id,assigned_at,updated_at,version from work_orders where "+where+" and id=?",this::row,args.toArray());
        if(rows.isEmpty()) throw new Failure(404,"NOT_FOUND");
        var result=rows.getFirst();
        MaintenanceSync.annotate(db,result);
        if (actor.canDispatch()) evaluations.annotate(result, actor.id().equals(result.get("assigneeId")));
        result.put("history",history.forOrder(id));return result;
    }
}
