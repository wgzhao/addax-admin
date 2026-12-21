package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService.WorkerInfo;
import com.wgzhao.addax.admin.service.AuthzService;
import lombok.AllArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cluster status API — exposes alive worker nodes and master identity.
 */
@RestController
@RequestMapping("/cluster")
@AllArgsConstructor
public class ClusterController
{
    private final WorkerHeartbeatService heartbeatService;
    private final MasterElectionService electionService;
    private final AuthzService authzService;

    /**
     * Returns all alive worker nodes with their current state.
     * The master node is identified via masterInstanceId in the response.
     * Encryption fingerprint fields are included only for admin callers and omitted for non-admins.
     */
    @GetMapping("/nodes")
    public ResponseEntity<Map<String, Object>> nodes()
    {
        List<WorkerInfo> workers = heartbeatService.getAliveWorkers();
        String masterInstanceId = electionService.getMasterInstanceId();
        boolean isAdmin = authzService.isAdmin();

        List<Map<String, Object>> nodes = workers.stream()
            .map(w -> {
                boolean isMaster = w.instanceId().equals(masterInstanceId);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("instanceId", w.instanceId());
                row.put("host", w.host());
                row.put("role", isMaster ? "MASTER/WORKER" : "WORKER");
                row.put("running", w.running());
                row.put("availableSlots", w.availableSlots());
                row.put("concurrentLimit", w.concurrentLimit());
                row.put("weight", w.weight());
                row.put("sourceRunning", w.sourceRunning());
                row.put("lastSeen", w.lastSeen() != null ? w.lastSeen().toString() : null);
                row.put("online", true);
                if (isAdmin) {
                    row.put("secretKeyFingerprint", w.secretKeyFingerprint());
                    row.put("secretCipherVersion", w.secretCipherVersion());
                }
                return row;
            })
            .sorted((a, b) -> {
                // master first
                boolean aMaster = "MASTER".equals(a.get("role"));
                boolean bMaster = "MASTER".equals(b.get("role"));
                if (aMaster && !bMaster) return -1;
                if (!aMaster && bMaster) return 1;
                return a.get("instanceId").toString().compareTo(b.get("instanceId").toString());
            })
            .toList();

        return ResponseEntity.ok(Map.of(
            "nodes", nodes,
            "masterInstanceId", masterInstanceId != null ? masterInstanceId : "",
            "totalNodes", nodes.size(),
            "timestamp", Instant.now().toString()
        ));
    }
}
