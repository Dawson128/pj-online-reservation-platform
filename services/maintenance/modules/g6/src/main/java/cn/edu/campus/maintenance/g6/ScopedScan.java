package cn.edu.campus.maintenance.g6;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import java.util.stream.Stream;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Keep decisions per target, never a copy of the candidate history. Null room means SYSTEM. */
final class ScopedScan {
    private ScopedScan(){}
    private static final int BATCH=100;
    private static final class NewTarget extends RuntimeException {}
    record Row<A>(Map<String,Object> data,A access){}

    static <A,T> T read(JdbcTemplate db,String sql,List<?> args,String order,UUID room,
            Function<Set<UUID>,Map<UUID,A>> authorize,BiFunction<Instant,Stream<Row<A>>,T> aggregate){
        var snapshot=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource())));
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        PreparedStatementSetter bind=ps->{
            ps.setFetchSize(BATCH);
            for(int i=0;i<args.size();i++)ps.setObject(i+1,args.get(i));
        };
        for(int attempt=0;attempt<2;attempt++){
            var grants=new HashMap<UUID,A>();
            // Own notifications are already restricted by recipient_id. An explicit room must
            // be checked even if it has no rows. Never call G5 with a live database cursor.
            if(authorize!=null){
                if(room!=null)grants.putAll(authorize.apply(Set.of(room)));
                else {
                    var targets=new LinkedHashSet<UUID>();
                    snapshot.executeWithoutResult(tx->{
                        try(var ids=db.queryForStream("select distinct room_id from ("+sql+") candidates",
                                bind,(rs,n)->rs.getObject(1,UUID.class))){
                            ids.forEach(targets::add);
                        }
                    });
                    var batch=new LinkedHashSet<UUID>();
                    for(UUID id:targets){
                        batch.add(id);
                        if(batch.size()==BATCH){grants.putAll(authorize.apply(batch));batch.clear();}
                    }
                    if(!batch.isEmpty())grants.putAll(authorize.apply(batch));
                }
            }
            // Only the final snapshot contributes rows, counts and asOf. If a new target
            // appeared during authorization, discard this aggregate before rediscovery.
            try{
                return snapshot.execute(tx->{
                    var at=db.queryForObject("select transaction_timestamp()",Timestamp.class).toInstant();
                    try(var rows=db.queryForStream(sql+order,bind,new ColumnMapRowMapper())){
                        return aggregate.apply(at,rows.map(row->{
                            var access=grants.get(row.get("room_id"));
                            if(authorize!=null&&access==null)throw new NewTarget();
                            return new Row<>(row,access);
                        }));
                    }
                });
            }catch(NewTarget changed){if(attempt==1)throw G6Error.unavailable();}
        }
        throw G6Error.unavailable();
    }
}
