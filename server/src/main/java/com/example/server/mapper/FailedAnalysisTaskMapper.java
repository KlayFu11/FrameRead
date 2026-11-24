package com.example.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.server.entity.FailedAnalysisTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface FailedAnalysisTaskMapper extends BaseMapper<FailedAnalysisTask> {
    @Update("""
            UPDATE failed_analysis_tasks SET status = 'REQUEUED', updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'FAILED'
            """)
    int markRequeued(@Param("id") Long id);
}
