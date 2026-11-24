package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStatus;
import com.example.server.mapper.AnalysisScopeDirectoryMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class AnalysisScopeDirectory {
    private final AnalysisScopeDirectoryMapper mapper;
    private final AnalysisWorkService work;
    private final MediaLifecycleService lifecycle;

    public AnalysisScopeDirectory(AnalysisScopeDirectoryMapper mapper, AnalysisWorkService work,
                                  MediaLifecycleService lifecycle) {
        this.mapper = mapper;
        this.work = work;
        this.lifecycle = lifecycle;
    }

    @Transactional(readOnly = true)
    public Page list(Long mediaId, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("页码必须大于 0，分页大小必须为 1 到 100");
        }
        lifecycle.requireActive(mediaId);
        long offset = (long) (page - 1) * pageSize;
        var rows = mapper.list(mediaId, work.now(), pageSize + 1, offset);
        var items = rows.stream().limit(pageSize)
                .map(row -> new Entry(row.goal(), AnalysisMode.valueOf(row.actualMode()),
                        TaskStatus.State.valueOf(row.projectedState()), row.resultReadable()))
                .toList();
        return new Page(items, rows.size() > pageSize);
    }

    public record Entry(String goal, AnalysisMode mode, TaskStatus.State state, boolean resultReadable) { }

    public record Page(List<Entry> items, boolean hasMore) { }
}
