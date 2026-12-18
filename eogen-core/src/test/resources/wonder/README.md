# Stubs of Project Wonder's migration API

The signatures of the Project Wonder and WebObjects classes that a generated
migration uses, so that `MigrationTest` can compile the migrations that eogen
generates and check that every call exists. They are written from Wonder's
API, and every overload of a method that a migration calls is here, so that
the compiler picks among the same ones.

Most have no bodies. Those that creating, renaming and dropping a table,
setting its primary key, and adding a foreign key go through do in
miniature what Wonder 7.4's do, so that `MigrationTest` can also run a
migration, on `FakeDatabase`, a connection that keeps the tables,
sequences and indexes that the statements make, each in its schema, the
constraints of foreign keys, each on its table, and the sequences that
columns' defaults draw from, and fails a transaction, and a rename to a
name with a schema, as PostgreSQL does. `EOSynchronizationFactory` has
the statements of a plugin with none of its own, and
`PostgresqlSynchronizationFactory` those of Wonder's PostgreSQL plugin,
which names a primary key's constraint after the table without its
schema, makes a sequence only for a key that is a number, and names a
foreign key's constraint in lower case, and makes an index for it, each
after the table without its schema. So a column has a type, which the
calls that make one give it, and `existingColumnNamed` gives
`Types.OTHER`, as Wonder's does, and its attribute's class comes from
its type, as in WebObjects 5.4.3. The constructors of `EOAdaptor` and
`JDBCContext` are for the tests.
