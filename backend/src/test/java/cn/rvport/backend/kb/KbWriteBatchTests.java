package cn.rvport.backend.kb;

import static org.assertj.core.api.Assertions.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class KbWriteBatchTests {
    @Test void countsPhysicalRowsAndUtf8BindingBytes() {
        List<Integer> sizes=new ArrayList<>();
        var batch=new KbWriteBatch(rows->sizes.add(rows.values().stream().mapToInt(List::size).sum()));
        for(int i=0;i<500;i++) batch.add(KbWriteBatch.Target.ENTITY,i);
        batch.add(KbWriteBatch.Target.VALUE,null,"中".repeat(1100000));
        batch.add(KbWriteBatch.Target.TEXT,"a".repeat(900000));
        batch.flush();
        batch.flush();
        assertThat(sizes).containsExactly(500,1,1);
        assertThat(batch.batches()).isEqualTo(3);
        assertThatIllegalArgumentException().isThrownBy(()->batch.add(KbWriteBatch.Target.VALUE,"x".repeat(4194304)));
    }

    @Test void verifiesUpdateCounts() throws SQLException {
        KbWriteBatch.verify(new int[]{1,Statement.SUCCESS_NO_INFO},2);
        for(var counts:List.of(new int[]{1},new int[]{1,0},new int[]{2,1},new int[]{Statement.EXECUTE_FAILED,1}))
            assertThatThrownBy(()->KbWriteBatch.verify(counts,2)).isInstanceOf(SQLException.class);
    }
}
