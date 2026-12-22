package com.company.project.infrastructure.logging;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.transaction.support.TransactionSynchronization.*;
class DetailProgressTest {
    @Test void channelCountsExcludeRollbackAndCheckpointReplay(){
        var p=new DetailProgress();
        var counts=new DetailProgress.Points();
        counts.add(1,"1-1",false);
        counts.add(1,"1-2",true);
        p.complete("plc",1,1,false,STATUS_ROLLED_BACK,10,counts);
        p.complete("plc",1,1,false,STATUS_COMMITTED,10,counts);
        p.complete("plc",1,1,true,STATUS_COMMITTED,10,counts);
        String line=p.take();
        assertTrue(line.contains("1-1缺值或无效=1"));
        assertTrue(line.contains("1-2有效=1"));
        assertNull(p.take());
        p.finish("plc",2,1,false,STATUS_COMMITTED,10);
        assertFalse(p.take().contains("1-1"));
    }
    @Test void rollbackAndReplayCannotInflateCommitVolume(){
        var p=new DetailProgress();
        p.finish("plc",1,12,false,STATUS_ROLLED_BACK,10);
        p.finish("plc",1,12,false,STATUS_COMMITTED,10);
        p.finish("plc",1,12,true,STATUS_COMMITTED,10);
        assertEquals("明细事务提交 1 批，提交批次含 12 个输入帧，检查点重复跳过 1 批，未确认成功 1 批",p.take());
        assertNull(p.take());
    }
}
