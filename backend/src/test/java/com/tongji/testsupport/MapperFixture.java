package com.tongji.testsupport;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;

import java.util.UUID;

/** Loads the unmodified application mapper XML against an isolated in-memory database. */
public final class MapperFixture {
    private MapperFixture() {}

    public static SqlSession open(String... resources) throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var configuration = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        for (String file : resources) {
            try (var in = MapperFixture.class.getResourceAsStream("/mapper/" + file)) {
                new XMLMapperBuilder(in, configuration, file, configuration.getSqlFragments()).parse();
            }
        }
        return new SqlSessionFactoryBuilder().build(configuration).openSession(true);
    }
}
