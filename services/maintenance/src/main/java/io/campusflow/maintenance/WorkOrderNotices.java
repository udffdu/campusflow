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
class WorkOrderNotices {
    private final JdbcTemplate db;
    private final URI endpoint;
    private final String key;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    WorkOrderNotices(JdbcTemplate db, ObjectMapper json, @Value("${maintenance.d-url}") String url,
                     @Value("${maintenance.service-key}") String key) {
        this.db=db;
        this.json=json;
        this.key=key;
        endpoint=URI.create(url+"/internal/v1/notifications");
    }

    static void queue(JdbcTemplate db, UUID event, UUID order, UUID recipient, String title) {
        db.update("""
            insert into work_order_notices(event_id,work_order_id,recipient_id,title)
            values(?,?,?,?)
            """,event,order,recipient,title);
    }

    @Scheduled(fixedDelay=3000)
    void tick() {
        var rows=db.queryForList("""
            with due as (select event_id from work_order_notices where accepted_at is null and retry_at<=now()
              order by retry_at limit 8 for update skip locked)
            update work_order_notices n set retry_at=now()+interval '1 minute'
            from due where n.event_id=due.event_id returning n.*
            """);
        for(var row:rows) {
            try {
                var body=Map.of("eventId",row.get("event_id"),"recipientId",row.get("recipient_id"),
                    "objectType","WORK_ORDER","objectId",row.get("work_order_id"),"title",row.get("title"),
                    "body","请登录校园资源协同平台查看工单详情。");
                var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3))
                    .header("Authorization","Bearer "+key).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
                if(http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode()==202)
                    db.update("update work_order_notices set accepted_at=now() where event_id=?",row.get("event_id"));
            } catch(InterruptedException e) { Thread.currentThread().interrupt();return; }
            catch(java.io.IOException retryLater) { /* Stable event id on the next attempt. */ }
        }
    }
}
