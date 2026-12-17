package com.hmdp.service;

import com.hmdp.dto.AppDetailView;
import com.hmdp.dto.BatchDetailView;
import com.hmdp.dto.DisplayCacheInvalidated.Kind;
import com.hmdp.dto.DisplayCacheInvalidated.Resource;
import com.hmdp.mapper.InviteStore;
import lombok.Value;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public class InviteDisplayQuery {
    private final InviteStore store;

    public InviteDisplayQuery(InviteStore store) {
        this.store = store;
    }

    public Lookup load(Resource resource) {
        List<Lookup> rows;
        if (resource.getKind() == Kind.APP) {
            rows = store.jdbc().query(
                    "SELECT /*+ MAX_EXECUTION_TIME(700) */ a.id,a.name,EXISTS (SELECT 1 FROM issue_batch b "
                            + "WHERE b.app_id=a.id AND b.status='PUBLISHED') AS visible FROM invite_app a WHERE a.id=?",
                    (rs, row) -> rs.getBoolean("visible")
                            ? new Lookup(new AppDetailView(rs.getLong("id"), rs.getString("name")), false)
                            : Lookup.HIDDEN, resource.getId());
        } else {
            rows = store.jdbc().query(
                    "SELECT /*+ MAX_EXECUTION_TIME(700) */ id,app_id,name,total,opens_at,closes_at,activation_seconds,status "
                            + "FROM issue_batch WHERE id=?",
                    (rs, row) -> "PUBLISHED".equals(rs.getString("status"))
                            ? new Lookup(new BatchDetailView(rs.getLong("id"), rs.getLong("app_id"), rs.getString("name"),
                            rs.getInt("total"), rs.getObject("opens_at", LocalDateTime.class),
                            rs.getObject("closes_at", LocalDateTime.class), rs.getInt("activation_seconds")), false)
                            : Lookup.HIDDEN, resource.getId());
        }
        return rows.isEmpty() ? Lookup.MISSING : rows.get(0);
    }

    @Value
    static class Lookup {
        static final Lookup MISSING = new Lookup(null, true);
        static final Lookup HIDDEN = new Lookup(null, false);

        Object data;
        boolean missing;
    }
}
