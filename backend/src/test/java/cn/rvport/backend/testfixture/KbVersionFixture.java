package cn.rvport.backend.testfixture;

import java.util.Arrays;
import org.jooq.Field;
import org.jooq.impl.DSL;

public final class KbVersionFixture {
    private KbVersionFixture() {}

    public static Field<?>[] fields(String... keys) {
        return Arrays.stream(keys).map(DSL::field).toArray(Field[]::new);
    }

    public static void finding(JooqMockDatabase db, String id) {
        db.enqueueResult(db.result(fields("seq","section","field_name"), new Object[]{1L,"ROOT",null}));
        db.enqueueResult(db.result(fields("seq","section","parent","value_type","field_name","val"),
                new Object[]{1L,"ROOT",null,"OBJECT",null,null},
                new Object[]{1L,"ROOT",0,"STRING","id",id}));
        db.enqueueResult(db.result(fields("owner_type","field_name","n")));
    }
}
