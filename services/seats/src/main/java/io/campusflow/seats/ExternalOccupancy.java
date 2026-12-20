package io.campusflow.seats;

import io.campusflow.seats.http.DQueryClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/internal/v1")
public class ExternalOccupancy {
    private final JdbcTemplate db;
    private final DQueryClient platform;
    private final String rooms, maintenance;

    public ExternalOccupancy(JdbcTemplate db,DQueryClient platform,
            @Value("${M2_OCCUPANCY_KEY:}") String rooms,@Value("${M3_OCCUPANCY_KEY:}") String maintenance) {
        this.db=db;
        this.platform=platform;
        this.rooms=rooms;
        this.maintenance=maintenance;
        if(!rooms.isBlank() && rooms.equals(maintenance)) throw new IllegalArgumentException("Use separate occupancy keys");
    }

    public record Change(UUID roomId,Instant startAt,Instant endAt,String desiredState,long operationVersion,String traceId) {}
    public record Receipt(UUID applicationId,UUID roomId,Instant startAt,Instant endAt,long operationVersion,String state,String reasonCode) {}

    private void authenticate(String header,String secret) {
        if(secret.length()<32 || header==null || !MessageDigest.isEqual(
                ("Bearer "+secret).getBytes(StandardCharsets.UTF_8),header.getBytes(StandardCharsets.UTF_8)))
            throw new SecurityException();
    }

    private Receipt find(String source,UUID id) {
        return db.query("select * from m1.external_occupancy where source=? and source_id=?", (rs,n) ->
            new Receipt(id,rs.getObject("room_id",UUID.class),
                source.equals("M2")?rs.getTimestamp("start_at").toInstant():null,
                source.equals("M2")?rs.getTimestamp("end_at").toInstant():null,
                rs.getLong("operation_version"),rs.getString("state"),rs.getString("reason")),source,id)
            .stream().findFirst().orElse(null);
    }

    @GetMapping("/room-occupancies/{id}")
    public ResponseEntity<Receipt> get(@PathVariable UUID id,@RequestHeader(value="Authorization",required=false) String auth) {
        authenticate(auth,rooms);
        return ResponseEntity.ofNullable(find("M2",id));
    }

    @PutMapping("/{kind:room-occupancies|maintenance-blocks}/{id}")
    @Transactional
    public ResponseEntity<?> put(@PathVariable String kind,@PathVariable UUID id,
            @RequestHeader(value="Authorization",required=false) String auth,@RequestBody Change c) {
        boolean room=kind.equals("room-occupancies");
        String source=room?"M2":"M3";
        authenticate(auth,room?rooms:maintenance);
        boolean release="RELEASED".equals(c.desiredState);
        if(c.roomId==null || c.operationVersion<1 || (!release && !(room?"ACTIVE":"BLOCKED").equals(c.desiredState))
                || (room ? c.startAt==null || c.endAt==null || !c.startAt.isBefore(c.endAt)
                    || c.startAt.getNano()%1000!=0 || c.endAt.getNano()%1000!=0 : c.startAt!=null || c.endAt!=null))
            return ResponseEntity.badRequest().body(Map.of("code","INVALID_OCCUPANCY"));

        // Serialize first delivery even if a competing payload names a different room.
        db.queryForList("select pg_advisory_xact_lock(?,?)",source.hashCode(),id.hashCode());
        var previous=find(source,id);
        if(previous!=null) {
            boolean wasRelease=previous.state.equals("RELEASED");
            if(!previous.roomId.equals(c.roomId) || !Objects.equals(previous.startAt,c.startAt)
                    || !Objects.equals(previous.endAt,c.endAt)
                    || (previous.operationVersion==c.operationVersion && wasRelease!=release)
                    || (previous.operationVersion<c.operationVersion && !release))
                return ResponseEntity.status(409).body(Map.of("code","OCCUPANCY_VERSION_CONFLICT"));
            if(previous.operationVersion>=c.operationVersion) return ResponseEntity.ok(previous);
        }
        db.queryForList("select pg_advisory_xact_lock(?)",OccupancyLocks.roomKey(c.roomId));
        String state=c.desiredState, reason=null;
        if(!release && room) {
            var resource=platform.call().room(c.roomId);
            var period=new TimeRange(c.startAt,c.endAt);
            if(!resource.effectiveActive() || !resource.schedule().covers(period)) reason="RESOURCE_DISABLED";
            else if(db.queryForObject("select exists(select 1 from m1.external_occupancy where room_id=? and state='BLOCKED')",Boolean.class,c.roomId))
                reason="MAINTENANCE_BLOCK";
            else if(blocked(db,c.roomId,period)) reason="RESERVATION_CONFLICT";
            else if(db.queryForObject("""
                    select exists(select 1 from m1.reservations where room_id=? and status in ('CONFIRMED','CHECKED_IN')
                    and start_at<? and end_at>?)
                    """,Boolean.class,c.roomId,Timestamp.from(c.endAt),Timestamp.from(c.startAt))) reason="RESERVATION_CONFLICT";
            if(reason!=null) state="CONFLICT";
        } else if(!release && db.queryForObject("""
                select exists(select 1 from m1.reservations where room_id=? and status in ('CONFIRMED','CHECKED_IN') and end_at>now())
                or exists(select 1 from m1.external_occupancy where room_id=? and state='ACTIVE' and end_at>now())
                """,Boolean.class,c.roomId,c.roomId)) reason="EXISTING_BOOKINGS";
        db.update("""
            insert into m1.external_occupancy(source,source_id,room_id,start_at,end_at,operation_version,desired,state,reason)
            values(?,?,?,?,?,?,?,?,?) on conflict(source,source_id) do update set
            operation_version=excluded.operation_version,desired=excluded.desired,state=excluded.state,
            reason=excluded.reason,updated_at=now()
            """,source,id,c.roomId,room?Timestamp.from(c.startAt):null,room?Timestamp.from(c.endAt):null,
                c.operationVersion,c.desiredState,state,reason);
        return ResponseEntity.ok(find(source,id));
    }

    static boolean blocked(JdbcTemplate db,UUID room,TimeRange period) {
        return db.queryForObject("""
            select exists(select 1 from m1.external_occupancy where room_id=? and
            (state='BLOCKED' or (state='ACTIVE' and start_at<? and end_at>?)))
            """,Boolean.class,room,Timestamp.from(period.endAt()),Timestamp.from(period.startAt()));
    }
}
