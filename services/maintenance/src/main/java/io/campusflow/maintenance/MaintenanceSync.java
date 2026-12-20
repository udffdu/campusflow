package io.campusflow.maintenance;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="m3.integration",havingValue="true")
class MaintenanceSync {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String base,key;

    MaintenanceSync(JdbcTemplate db,ObjectMapper json,@Value("${M1_URL}") String base,
                    @Value("${M3_OCCUPANCY_KEY}") String key) {
        this.db=db;
        this.json=json;
        this.base=base;
        this.key=key;
        if(key.length()<32) throw new IllegalArgumentException("M3 occupancy key too short");
    }

    @Scheduled(fixedDelay=1500)
    void deliver() {
        // Retry after a crashed sender. M1 deduplicates by work order and version.
        var batch=db.queryForList("""
            with due as (select work_order_id,operation_version from maintenance_intents pending
              where sync_status='UNCONFIRMED' and retry_at<=now()
              and not exists(select 1 from maintenance_intents newer
                  where newer.work_order_id=pending.work_order_id and newer.operation_version>pending.operation_version)
              order by retry_at limit 8 for update skip locked)
            update maintenance_intents i set retry_at=now()+interval '30 seconds'
            from due where i.work_order_id=due.work_order_id and i.operation_version=due.operation_version
            returning i.*
            """);
        for(var entry:batch) {
            try { send(entry); }
            catch(InterruptedException e) { Thread.currentThread().interrupt();return; }
            catch(java.io.IOException e) { /* durable retry */ }
        }
    }

    private void send(Map<String,Object> entry) throws java.io.IOException, InterruptedException {
        String id=entry.get("work_order_id").toString(),room=entry.get("room_id").toString();
        long version=(long)entry.get("operation_version");
        String target=(String)entry.get("target");
        var request=HttpRequest.newBuilder(URI.create(base+"/internal/v1/maintenance-blocks/"+id))
            .timeout(Duration.ofSeconds(3)).header("Authorization","Bearer "+key)
            .header("Content-Type","application/json").PUT(HttpRequest.BodyPublishers.ofString(
                json.writeValueAsString(Map.of("roomId",room,"operationVersion",version,"desiredState",target)))).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200) return;
        var ack=json.readTree(response.body());
        if(!id.equals(ack.path("applicationId").asText()) || !room.equals(ack.path("roomId").asText())
                || !target.equals(ack.path("state").asText()) || version!=ack.path("operationVersion").asLong()) return;
        db.update("""
            update maintenance_intents set sync_status='CONFIRMED',existing_bookings=?
            where work_order_id=? and operation_version=?
            ""","EXISTING_BOOKINGS".equals(ack.path("reasonCode").asText()),entry.get("work_order_id"),version);
    }

    static void annotate(JdbcTemplate db,Map<String,Object> order) {
        var rows=db.queryForList("""
            select sync_status,existing_bookings from maintenance_intents
            where work_order_id=? order by operation_version desc limit 1
            """,order.get("id"));
        if(rows.isEmpty()) return;
        order.put("maintenanceSync",rows.getFirst().get("sync_status"));
        order.put("existingBookings",rows.getFirst().get("existing_bookings"));
    }
}
