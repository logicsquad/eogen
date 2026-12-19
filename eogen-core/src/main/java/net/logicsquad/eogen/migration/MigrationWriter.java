package net.logicsquad.eogen.migration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import net.logicsquad.eogen.migration.Schema.Column;
import net.logicsquad.eogen.migration.Schema.ForeignKey;
import net.logicsquad.eogen.migration.Schema.Index;
import net.logicsquad.eogen.migration.Schema.Table;

/**
 * Writes the body of a migration's {@code upgrade} method: the calls to
 * Project Wonder's migration API that change a model's tables from one
 * version of the model to another.
 * <p>
 * Where it can't decide, it writes a gap: a {@code // TODO eogen:} comment
 * that says what to decide, and the identifier {@link #GAP}, which doesn't
 * compile, so that the migration can't run until someone fills it in. A gap
 * is left for the value that a new column that doesn't allow null needs in
 * the rows a table already has, unless its attribute has a {@code default};
 * for the rows where a column is null when it no longer allows null; for a
 * column, or a table, that is dropped while another is added, which may be a
 * rename; for a column whose type changes; for a primary key that changes;
 * for a foreign key or an index that is dropped, for which Wonder has no
 * call; and for a table that moves to another schema, which Wonder's rename
 * doesn't do on PostgreSQL. An attribute that keeps its name while its
 * column's changes renames the column, and an entity that keeps its name
 * while its table's changes renames the table, with
 * {@link #RENAME_TABLE a method} that does what Wonder's call does, and more
 * where that fails: Wonder's gives a table in a schema the new name with the
 * schema, where some databases take only the name without, and Derby renames
 * no table that a foreign key references, of this model or another.
 * </p>
 * <p>
 * The calls come in this order: for each table that both versions have, in
 * name order, the gaps for its dropped foreign keys and indexes, its renamed,
 * added, changed and dropped columns, and its new indexes; then the new
 * tables, with their columns, primary keys and indexes; then the new foreign
 * keys, once every table they need exists; and last the dropped tables.
 * </p>
 * <p>
 * Wonder's drop of a table leaves the primary key support that
 * {@code setPrimaryKey} made for it, such as PostgreSQL's sequence, so each
 * dropped table is followed by a call to
 * {@link #DROP_PRIMARY_KEY_SUPPORT a method} that drops it. Wonder's rename of
 * a table leaves it under the old name, by which the database's plugin no
 * longer finds it, and its primary key constraint under a name that may come
 * from the old one, so the rename of a table with a primary key is followed by
 * a call to {@link #RENAME_PRIMARY_KEY_CONSTRAINT another} that renames the
 * constraint, and one to {@link #MOVE_PRIMARY_KEY_SUPPORT a third} that moves
 * the support to the new name. The plugin may name the constraint and the
 * index of each foreign key after the table and the columns at each end, and
 * the rename of the table, or of one of those columns, leaves them under the
 * old names too, so each foreign key that the table had, or whose column is
 * renamed, gets a call to {@link #RENAME_FOREIGN_KEY a fourth} after the
 * columns' renames, which renames the constraint and the index. The migration
 * has the methods too, as {@link #getMethodLines()} gives them. Each finds the
 * table under its new name, with its schema.
 * </p>
 * <p>
 * A table or a column that the model keeps, though it no longer maps it, is
 * neither dropped nor changed, and nor are its foreign keys and indexes, or
 * the foreign keys into a kept table. One that the earlier version kept, and
 * that the model now neither maps nor keeps, is dropped. A kept column that
 * doesn't allow null leaves a gap, since a row can't be inserted without it.
 * </p>
 * <p>
 * It also notes the other models whose tables the calls need, for the
 * migration to depend on: the models that create the destinations of the
 * foreign keys it adds, and the model of a table that it adds a partial
 * entity's columns to.
 * </p>
 */
final class MigrationWriter {
	/**
	 * The identifier that marks a gap, which doesn't compile.
	 */
	static final String GAP = "EOGEN_GAP";

	/**
	 * The name of the method, which a migration that drops a table has, that
	 * drops the table's primary key support.
	 */
	static final String DROP_PRIMARY_KEY_SUPPORT = "dropPrimaryKeySupport";

	/**
	 * The name of the method, which a migration that renames a table with a
	 * primary key has, that moves the table's primary key support from its old
	 * name to its new one.
	 */
	static final String MOVE_PRIMARY_KEY_SUPPORT = "movePrimaryKeySupport";

	/**
	 * The name of the method, which a migration that renames a table with a
	 * primary key has, that renames the table's primary key constraint where
	 * the database's plugin names it after the table.
	 */
	static final String RENAME_PRIMARY_KEY_CONSTRAINT = "renamePrimaryKeyConstraint";

	/**
	 * The name of the method, which a migration that renames a table with a
	 * foreign key, or a column at either end of one, has, that renames the
	 * foreign key's constraint and the index that the database's plugin made
	 * for it, where it names them after the table and the columns.
	 */
	static final String RENAME_FOREIGN_KEY = "renameForeignKey";

	/**
	 * The name of the method, which a migration that renames a table, and keeps
	 * it in its schema, has, that renames the table.
	 */
	static final String RENAME_TABLE = "renameTable";

	/**
	 * The placeholder that a gap has for the name of one of several new tables.
	 */
	private static final String NEW_TABLE = "<new>";

	/**
	 * The classes that {@link #RENAME_TABLE_METHOD} uses, with
	 * {@link #REPLACE_FOREIGN_KEYS_METHOD} and
	 * {@link #EXECUTE_ALL_OR_NONE_METHOD}, which it calls.
	 */
	private static final List<String> RENAME_TABLE_IMPORTS = Collections.unmodifiableList(Arrays.asList("java.sql.Connection", "java.sql.DatabaseMetaData", "java.sql.ResultSet",
			"java.sql.SQLException", "java.sql.Savepoint", "java.util.Map", "java.util.TreeMap", "com.webobjects.eoaccess.EOSQLExpression", "com.webobjects.foundation.NSArray",
			"com.webobjects.foundation.NSMutableArray", "com.webobjects.jdbcadaptor.JDBCContext", "er.extensions.jdbc.ERXJDBCUtilities", "er.extensions.migration.ERXMigrationTable"));

	/**
	 * The method that renames a table in its schema, or in none, indented for a
	 * class, after an empty line. Wonder's {@code renameTo} gives the
	 * database's plugin the new name as it is, with its schema, which MySQL's
	 * and H2's renames take, but PostgreSQL's and Derby's don't: they take a
	 * name without a schema, and keep the table in its own. MySQL's would take
	 * that as a name in the current database, so the method gives the plugin
	 * the new name as {@code renameTo} does first, in a savepoint, and only if
	 * that fails the name without its schema. Derby renames no table that a
	 * foreign key references, which may be another model's, so that the writer
	 * can't tell, so only if that fails too does the method rename it without
	 * them. The last try, whose failure fails the migration, is the plugin's
	 * statement alone, so that the failure is its own.
	 */
	private static final List<String> RENAME_TABLE_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Renames a table in its schema, or in none, which Wonder's renameTo doesn't do on every database. It",
			"\t * gives the database's plugin the new name with the schema, which MySQL's rename takes, but PostgreSQL's",
			"\t * doesn't, taking a name without one, in the table's own. So the plugin's statement runs with the new",
			"\t * name as it is, and only if that fails with the name alone, which MySQL's would take as in the current",
			"\t * database. Derby renames no table that a foreign key references, so only if that fails too does the",
			"\t * statement run without them.",
			"\t */",
			"\tprivate static void " + RENAME_TABLE + "(ERXMigrationDatabase database, ERXMigrationTable table, String newName) throws SQLException {",
			"\t\tString name = newName.substring(newName.lastIndexOf('.') + 1);",
			"\t\tNSArray<EOSQLExpression> rename = table._renameToExpressions(name);",
			"\t\tif (!executeAllOrNone(database, table._renameToExpressions(newName)) && (name.equals(newName) || !executeAllOrNone(database, rename))",
			"\t\t\t\t&& !replaceForeignKeys(database, table.name(), null, name, rename)) {",
			"\t\t\tERXJDBCUtilities.executeUpdateScript(database.adaptorChannel(), ERXMigrationDatabase._stringsForExpressions(rename));",
			"\t\t}",
			"\t\ttable._setName(newName);",
			"\t}"));

	/**
	 * The classes that the methods for a table's primary key use, any of them
	 * with {@link #PRIMARY_KEY_ENTITY_GROUP_METHOD} and
	 * {@link #EXECUTE_ALL_OR_NONE_METHOD}, which they call.
	 */
	private static final List<String> PRIMARY_KEY_SUPPORT_IMPORTS = Collections.unmodifiableList(Arrays.asList("java.sql.Connection", "java.sql.SQLException", "java.sql.Savepoint",
			"com.webobjects.eoaccess.EOAttribute", "com.webobjects.eoaccess.EOEntity", "com.webobjects.eoaccess.EOSQLExpression", "com.webobjects.foundation.NSArray",
			"com.webobjects.foundation.NSMutableArray", "com.webobjects.jdbcadaptor.JDBCContext", "er.extensions.jdbc.ERXJDBCUtilities", "er.extensions.migration.ERXMigrationColumn",
			"er.extensions.migration.ERXMigrationTable"));

	/**
	 * The method that drops a dropped table's primary key support, indented for
	 * a class, after an empty line. It asks the database's plugin for the
	 * statements, as {@code ERXMigrationTable}'s own {@code dropPrimaryKey}
	 * does, but that fails where a plugin has none.
	 */
	private static final List<String> DROP_PRIMARY_KEY_SUPPORT_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Drops what the primary key of a dropped table needed, such as its sequence on PostgreSQL, which the",
			"\t * table's drop leaves behind. A database that has none, or that needs none, stays as it is.",
			"\t */",
			"\tprivate static void " + DROP_PRIMARY_KEY_SUPPORT + "(ERXMigrationDatabase database, ERXMigrationTable table, String... primaryKey) throws SQLException {",
			"\t\tNSMutableArray<ERXMigrationColumn> columns = new NSMutableArray<ERXMigrationColumn>();",
			"\t\tfor (String column : primaryKey) {",
			"\t\t\tcolumns.addObject(table.existingColumnNamed(column));",
			"\t\t}",
			"\t\texecuteAllOrNone(database, database.synchronizationFactory().dropPrimaryKeySupportStatementsForEntityGroup(primaryKeyEntityGroup(table, table.name(), columns)));",
			"\t}"));

	/**
	 * The method that moves a renamed table's primary key support, indented
	 * for a class, after an empty line. It drops the support under the old name
	 * and under the new one, where a table of that name may have left it, or
	 * the application made it once it found none, and then makes it with the
	 * statements that {@code setPrimaryKey} ran. The plugin makes them from
	 * the primary key's attributes, and PostgreSQL's makes a sequence only for
	 * a number, but {@code existingColumnNamed} gives a column no type: so each
	 * column comes with its type, and the method makes the column as
	 * {@code existingColumnNamed} would, with that type.
	 */
	private static final List<String> MOVE_PRIMARY_KEY_SUPPORT_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Moves what the primary key of a renamed table needs, such as its sequence on PostgreSQL, from the",
			"\t * table's old name, by which the database's plugin no longer finds it, to its new one: it drops what",
			"\t * there is under either name, then makes it as setPrimaryKey did. A database that needs none stays as",
			"\t * it is. Each column of the primary key comes with its type, one of java.sql.Types, since a plugin may",
			"\t * make support only for a number.",
			"\t */",
			"\tprivate static void " + MOVE_PRIMARY_KEY_SUPPORT + "(ERXMigrationDatabase database, ERXMigrationTable table, String oldName, Object... primaryKey) throws SQLException {",
			"\t\tNSMutableArray<ERXMigrationColumn> columns = new NSMutableArray<ERXMigrationColumn>();",
			"\t\tfor (int i = 0; i < primaryKey.length; i += 2) {",
			"\t\t\t// As existingColumnNamed makes a column, but with its type.",
			"\t\t\tERXMigrationColumn column = table._newColumn((String) primaryKey[i], (Integer) primaryKey[i + 1], 0, 0, 0, false, null, null, false);",
			"\t\t\tcolumn._setNew(false);",
			"\t\t\tcolumns.addObject(column);",
			"\t\t}",
			"\t\tNSArray<EOEntity> entityGroup = primaryKeyEntityGroup(table, table.name(), columns);",
			"\t\texecuteAllOrNone(database, database.synchronizationFactory().dropPrimaryKeySupportStatementsForEntityGroup(primaryKeyEntityGroup(table, oldName, columns)));",
			"\t\t// A table that had the new name may have left support under it, or the application made it.",
			"\t\texecuteAllOrNone(database, database.synchronizationFactory().dropPrimaryKeySupportStatementsForEntityGroup(entityGroup));",
			"\t\texecuteAllOrNone(database, database.synchronizationFactory().primaryKeySupportStatementsForEntityGroup(entityGroup));",
			"\t}"));

	/**
	 * The classes that {@link #RENAME_PRIMARY_KEY_CONSTRAINT_METHOD} uses, as
	 * well as {@link #PRIMARY_KEY_SUPPORT_IMPORTS}.
	 */
	private static final List<String> RENAME_PRIMARY_KEY_CONSTRAINT_IMPORTS = Collections.unmodifiableList(Arrays.asList("java.util.regex.Matcher", "java.util.regex.Pattern"));

	/**
	 * The method that renames a renamed table's primary key constraint, and the
	 * one that it calls, indented for a class, each after an empty line.
	 * PostgreSQL's plugin names the constraint after the table, as DB2's and
	 * FrontBase's do, and on PostgreSQL the constraint's index shares its name
	 * with tables and sequences, so that a table made later under the old name
	 * couldn't have its own. Wonder has no call to rename a constraint, and a
	 * plugin no statement, so the method writes the SQL itself, with the names
	 * of the table and the constraint as the plugin writes them in the
	 * statement that adds the constraint. Dropping the constraint and adding it
	 * again would fail where a foreign key references it, or drop the foreign
	 * key too. A plugin that doesn't name the constraint, as WebObjects' own
	 * doesn't, leaves nothing to rename.
	 */
	private static final List<String> RENAME_PRIMARY_KEY_CONSTRAINT_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Renames the primary key constraint of a renamed table, where the database's plugin names it after the",
			"\t * table, as PostgreSQL's does, so that a table made later under the old name can have its own. Wonder",
			"\t * has no call for it, so the SQL is ALTER TABLE's RENAME CONSTRAINT, with the names that the plugin",
			"\t * writes. A database whose constraint has the new name already, or that has no such statement, stays",
			"\t * as it is.",
			"\t */",
			"\tprivate static void " + RENAME_PRIMARY_KEY_CONSTRAINT + "(ERXMigrationDatabase database, ERXMigrationTable table, String oldName, String... primaryKey) throws SQLException {",
			"\t\tNSMutableArray<ERXMigrationColumn> columns = new NSMutableArray<ERXMigrationColumn>();",
			"\t\tfor (String column : primaryKey) {",
			"\t\t\tcolumns.addObject(table.existingColumnNamed(column));",
			"\t\t}",
			"\t\tMatcher oldConstraint = primaryKeyConstraint(database, primaryKeyEntityGroup(table, oldName, columns));",
			"\t\tMatcher newConstraint = primaryKeyConstraint(database, primaryKeyEntityGroup(table, table.name(), columns));",
			"\t\tif (oldConstraint != null && newConstraint != null && !oldConstraint.group(2).equals(newConstraint.group(2))) {",
			"\t\t\texecuteAllOrNone(database, new NSArray<EOSQLExpression>(database.synchronizationFactory()._expressionForString(\"ALTER TABLE \" + newConstraint.group(1)",
			"\t\t\t\t\t+ \" RENAME CONSTRAINT \" + oldConstraint.group(2) + \" TO \" + newConstraint.group(2))));",
			"\t\t}",
			"\t}",
			"",
			"\t/**",
			"\t * Returns the statement of the database's plugin that adds a table's primary key constraint, matched",
			"\t * for the names of the table and of the constraint, or null if the plugin doesn't name the constraint.",
			"\t */",
			"\tprivate static Matcher primaryKeyConstraint(ERXMigrationDatabase database, NSArray<EOEntity> entityGroup) {",
			"\t\tNSArray<EOSQLExpression> expressions = database.synchronizationFactory().primaryKeyConstraintStatementsForEntityGroup(entityGroup);",
			"\t\tif (expressions != null) {",
			"\t\t\tfor (EOSQLExpression expression : expressions) {",
			"\t\t\t\tMatcher matcher = Pattern.compile(\"ALTER\\\\s+TABLE\\\\s+(.+?)\\\\s+ADD\\\\s+CONSTRAINT\\\\s+(.+?)\\\\s+PRIMARY\\\\s+KEY\", Pattern.CASE_INSENSITIVE).matcher(expression.statement());",
			"\t\t\t\tif (matcher.find()) {",
			"\t\t\t\t\treturn matcher;",
			"\t\t\t\t}",
			"\t\t\t}",
			"\t\t}",
			"\t\treturn null;",
			"\t}"));

	/**
	 * The classes that {@link #RENAME_FOREIGN_KEY_METHOD} uses, with
	 * {@link #REPLACE_FOREIGN_KEYS_METHOD} and
	 * {@link #EXECUTE_ALL_OR_NONE_METHOD}, which it calls.
	 */
	private static final List<String> RENAME_FOREIGN_KEY_IMPORTS = Collections.unmodifiableList(Arrays.asList("java.sql.Connection", "java.sql.DatabaseMetaData", "java.sql.ResultSet",
			"java.sql.SQLException", "java.sql.Savepoint", "java.util.Map", "java.util.TreeMap", "java.util.regex.Matcher", "java.util.regex.Pattern",
			"com.webobjects.eoaccess.EORelationship", "com.webobjects.eoaccess.EOSQLExpression", "com.webobjects.foundation.NSArray", "com.webobjects.foundation.NSMutableArray",
			"com.webobjects.jdbcadaptor.JDBCContext", "er.extensions.jdbc.ERXJDBCUtilities", "er.extensions.migration.ERXMigrationColumn", "er.extensions.migration.ERXMigrationTable"));

	/**
	 * The method that renames a foreign key's constraint and index, and the one
	 * that it calls, indented for a class, each after an empty line. WebObjects
	 * names a foreign key's constraint after the table and the first column at
	 * each end, as PostgreSQL's plugin does, and PostgreSQL's plugin makes an
	 * index for each foreign key and names it after the table and the foreign
	 * key's columns, as DB2's does. On PostgreSQL a constraint's name needs to
	 * be unique on its table, and on H2 in its schema, and an index shares its
	 * name with tables and sequences, so that a table or a column made later
	 * under an old name couldn't have a foreign key of its own. Wonder has no
	 * call to rename either, and a plugin no statement, so the method writes
	 * the SQL itself, with the names that the plugin writes in the statements
	 * that add the foreign key, which it gives for a relationship that the
	 * method builds as {@code addForeignKey} does. The new names are those that
	 * the plugin would give them now, after the table's and the columns' names
	 * in the model now. Derby needs a constraint's name to be unique in its
	 * schema too, but has no statement to rename one, so there the method
	 * drops the foreign key and adds it again.
	 */
	private static final List<String> RENAME_FOREIGN_KEY_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Renames the constraint and the index that the database's plugin named for a foreign key after its",
			"\t * table and columns, as PostgreSQL's does, once one of them is renamed, so that a table or a column made",
			"\t * later under an old name can have a foreign key of its own. Wonder has no call for it, so the SQL is",
			"\t * ALTER TABLE's RENAME CONSTRAINT and ALTER INDEX's RENAME TO, with the names that the plugin writes:",
			"\t * after the old names of the table and of the columns at each end, and after their names now. A",
			"\t * database that can't rename a constraint, as Derby can't, gets the foreign key again under the new",
			"\t * name. One whose constraint or index has the new name already, or that has no such constraint or",
			"\t * index, or no statement for an index, stays as it is.",
			"\t */",
			"\tprivate static void " + RENAME_FOREIGN_KEY + "(ERXMigrationDatabase database, ERXMigrationTable table, String oldName, String[] oldColumns, String[] columns,",
			"\t\t\tString destinationTable, String[] oldDestinationColumns, String... destinationColumns) throws SQLException {",
			"\t\tString constraint = \"ALTER\\\\s+TABLE\\\\s+(\\\\S+)\\\\s+ADD\\\\s+CONSTRAINT\\\\s+(\\\\S+)\\\\s+FOREIGN\\\\s+KEY\";",
			"\t\tMatcher oldConstraint = foreignKeyStatement(database, table, oldName, oldColumns, destinationTable, oldDestinationColumns, constraint);",
			"\t\tMatcher newConstraint = foreignKeyStatement(database, table, table.name(), columns, destinationTable, destinationColumns, constraint);",
			"\t\tif (oldConstraint != null && newConstraint != null && !oldConstraint.group(2).equals(newConstraint.group(2))",
			"\t\t\t\t&& !executeAllOrNone(database, new NSArray<EOSQLExpression>(database.synchronizationFactory()._expressionForString(\"ALTER TABLE \" + newConstraint.group(1)",
			"\t\t\t\t\t\t+ \" RENAME CONSTRAINT \" + oldConstraint.group(2) + \" TO \" + newConstraint.group(2))))) {",
			"\t\t\treplaceForeignKeys(database, newConstraint.group(1), oldConstraint.group(2), newConstraint.group(2), new NSArray<EOSQLExpression>());",
			"\t\t}",
			"\t\tString index = \"CREATE\\\\s+INDEX\\\\s+(\\\\S+)\\\\s+ON\\\\s+([^\\\\s(]+)\";",
			"\t\tMatcher oldIndex = foreignKeyStatement(database, table, oldName, oldColumns, destinationTable, oldDestinationColumns, index);",
			"\t\tMatcher newIndex = foreignKeyStatement(database, table, table.name(), columns, destinationTable, destinationColumns, index);",
			"\t\tif (oldIndex != null && newIndex != null && !oldIndex.group(1).equals(newIndex.group(1))) {",
			"\t\t\t// The index is in its table's schema, which the plugin names the table with.",
			"\t\t\tString schema = newIndex.group(2).substring(0, newIndex.group(2).lastIndexOf('.') + 1);",
			"\t\t\texecuteAllOrNone(database, new NSArray<EOSQLExpression>(database.synchronizationFactory()._expressionForString(\"ALTER INDEX \" + schema + oldIndex.group(1)",
			"\t\t\t\t\t+ \" RENAME TO \" + newIndex.group(1))));",
			"\t\t}",
			"\t}",
			"",
			"\t/**",
			"\t * Returns the statement of the database's plugin, for a foreign key of a table under a name, that a",
			"\t * pattern finds, matched, or null if it has none.",
			"\t */",
			"\tprivate static Matcher foreignKeyStatement(ERXMigrationDatabase database, ERXMigrationTable table, String name, String[] columns, String destinationTable,",
			"\t\t\tString[] destinationColumns, String pattern) {",
			"\t\tERXMigrationColumn[] sourceColumns = new ERXMigrationColumn[columns.length];",
			"\t\tfor (int i = 0; i < columns.length; i++) {",
			"\t\t\tsourceColumns[i] = table.existingColumnNamed(columns[i]);",
			"\t\t}",
			"\t\tERXMigrationColumn[] destinations = new ERXMigrationColumn[destinationColumns.length];",
			"\t\tfor (int i = 0; i < destinationColumns.length; i++) {",
			"\t\t\tdestinations[i] = database.existingColumnNamed(destinationTable, destinationColumns[i]);",
			"\t\t}",
			"\t\t// As addForeignKey builds it, but under the name.",
			"\t\tEORelationship relationship = table._newRelationship(sourceColumns, destinations);",
			"\t\trelationship.entity().setExternalName(name);",
			"\t\tNSArray<EOSQLExpression> expressions = database.synchronizationFactory().foreignKeyConstraintStatementsForRelationship(relationship);",
			"\t\tif (expressions != null) {",
			"\t\t\tfor (EOSQLExpression expression : expressions) {",
			"\t\t\t\tMatcher matcher = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(expression.statement());",
			"\t\t\t\tif (matcher.find()) {",
			"\t\t\t\t\treturn matcher;",
			"\t\t\t\t}",
			"\t\t\t}",
			"\t\t}",
			"\t\treturn null;",
			"\t}"));

	/**
	 * The method that {@link #RENAME_TABLE_METHOD} and
	 * {@link #RENAME_FOREIGN_KEY_METHOD} call once a rename fails, indented for
	 * a class, after an empty line. Derby renames neither a table that a
	 * foreign key references nor a constraint, but takes both once the foreign
	 * keys are dropped. The database's own metadata gives them, so that those
	 * of other models' tables are there too, each with the tables at each end
	 * under the names they have by then, its columns and its rules. PostgreSQL
	 * and H2 rename both, so a rename that fails there has another cause, which
	 * this leaves alone: there is no foreign key of the old name, or the
	 * statements fail too and are undone. Where a statement ends the
	 * transaction, as on MySQL, they couldn't be undone, and a foreign key
	 * could be lost, so there it does nothing. Nor does it where a foreign key
	 * is deferrable, which it has no statement for, or where the table has no
	 * schema in its name and the metadata gives foreign keys of tables of that
	 * name in two, only one of which is the table.
	 */
	private static final List<String> REPLACE_FOREIGN_KEYS_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Drops foreign keys, runs a rename, and adds them again as they were, for a database such as Derby,",
			"\t * which can't rename a table that a foreign key references, or a constraint. They are those that",
			"\t * reference the table, which then has the new name, or the table's own under a constraint's name, which",
			"\t * then has the new name. Returns false, with nothing changed, if there are none, if one fails, or if a",
			"\t * failure couldn't be undone, as on MySQL, whose statements of this kind end the transaction.",
			"\t */",
			"\tprivate static boolean replaceForeignKeys(ERXMigrationDatabase database, String table, String constraint, String newName, NSArray<EOSQLExpression> rename) throws SQLException {",
			"\t\tConnection connection = ((JDBCContext) database.adaptorChannel().adaptorContext()).connection();",
			"\t\tDatabaseMetaData metaData = connection.getMetaData();",
			"\t\tif (connection.getAutoCommit() || !metaData.supportsSavepoints() || metaData.dataDefinitionCausesTransactionCommit()) {",
			"\t\t\treturn false;",
			"\t\t}",
			"\t\tString stored = metaData.storesUpperCaseIdentifiers() ? table.toUpperCase() : metaData.storesLowerCaseIdentifiers() ? table.toLowerCase() : table;",
			"\t\tString schema = stored.contains(\".\") ? stored.substring(0, stored.lastIndexOf('.')) : null;",
			"\t\tString name = stored.substring(stored.lastIndexOf('.') + 1);",
			"\t\tString quote = metaData.getIdentifierQuoteString();",
			"\t\t// In the order of the metadata's importedKeyCascade and the rest.",
			"\t\tString[] rules = { \"CASCADE\", \"RESTRICT\", \"SET NULL\", \"NO ACTION\", \"SET DEFAULT\" };",
			"\t\t// The schema that the table is in. The metadata gives the tables of its name in every one, if it has none.",
			"\t\tString ownSchema = null;",
			"\t\t// Each foreign key's drop, the start of its addition, its columns, the table it references, that",
			"\t\t// table's columns and its rules, by its drop. There is a row for each of its columns, in their order.",
			"\t\tMap<String, String[]> foreignKeys = new TreeMap<String, String[]>();",
			"\t\tResultSet row = constraint == null ? metaData.getExportedKeys(null, schema, name) : metaData.getImportedKeys(null, schema, name);",
			"\t\ttry {",
			"\t\t\twhile (row.next()) {",
			"\t\t\t\tif (constraint != null && !constraint.equalsIgnoreCase(row.getString(\"FK_NAME\"))) {",
			"\t\t\t\t\tcontinue;",
			"\t\t\t\t}",
			"\t\t\t\tString rowSchema = String.valueOf(row.getString(constraint == null ? \"PKTABLE_SCHEM\" : \"FKTABLE_SCHEM\"));",
			"\t\t\t\tif (ownSchema != null && !ownSchema.equals(rowSchema) || row.getInt(\"DEFERRABILITY\") != DatabaseMetaData.importedKeyNotDeferrable) {",
			"\t\t\t\t\treturn false;",
			"\t\t\t\t}",
			"\t\t\t\townSchema = rowSchema;",
			"\t\t\t\tString sourceSchema = row.getString(\"FKTABLE_SCHEM\") == null ? \"\" : quote + row.getString(\"FKTABLE_SCHEM\") + quote + \".\";",
			"\t\t\t\tString destinationSchema = row.getString(\"PKTABLE_SCHEM\") == null ? \"\" : quote + row.getString(\"PKTABLE_SCHEM\") + quote + \".\";",
			"\t\t\t\tString source = constraint == null ? sourceSchema + quote + row.getString(\"FKTABLE_NAME\") + quote : table;",
			"\t\t\t\tString destination = destinationSchema + quote + row.getString(\"PKTABLE_NAME\") + quote;",
			"\t\t\t\tString foreignKey = quote + row.getString(\"FK_NAME\") + quote;",
			"\t\t\t\tString drop = \"ALTER TABLE \" + source + \" DROP CONSTRAINT \" + foreignKey;",
			"\t\t\t\tString[] parts = foreignKeys.get(drop);",
			"\t\t\t\tif (parts == null) {",
			"\t\t\t\t\tString newDestination = constraint == null ? destinationSchema + newName : destination;",
			"\t\t\t\t\t// A table can reference itself.",
			"\t\t\t\t\tString newSource = source.equals(destination) ? newDestination : source;",
			"\t\t\t\t\tparts = new String[] { \"ALTER TABLE \" + newSource + \" ADD CONSTRAINT \" + (constraint == null ? foreignKey : newName) + \" FOREIGN KEY (\", \"\",",
			"\t\t\t\t\t\t\t\") REFERENCES \" + newDestination + \" (\", \"\", \") ON DELETE \" + rules[row.getInt(\"DELETE_RULE\")] + \" ON UPDATE \" + rules[row.getInt(\"UPDATE_RULE\")] };",
			"\t\t\t\t\tforeignKeys.put(drop, parts);",
			"\t\t\t\t}",
			"\t\t\t\tparts[1] += (parts[1].length() == 0 ? \"\" : \", \") + quote + row.getString(\"FKCOLUMN_NAME\") + quote;",
			"\t\t\t\tparts[3] += (parts[3].length() == 0 ? \"\" : \", \") + quote + row.getString(\"PKCOLUMN_NAME\") + quote;",
			"\t\t\t}",
			"\t\t} finally {",
			"\t\t\trow.close();",
			"\t\t}",
			"\t\tif (foreignKeys.isEmpty()) {",
			"\t\t\treturn false;",
			"\t\t}",
			"\t\tNSMutableArray<EOSQLExpression> expressions = new NSMutableArray<EOSQLExpression>();",
			"\t\tfor (String drop : foreignKeys.keySet()) {",
			"\t\t\texpressions.addObject(database.synchronizationFactory()._expressionForString(drop));",
			"\t\t}",
			"\t\texpressions.addObjectsFromArray(rename);",
			"\t\tfor (String[] parts : foreignKeys.values()) {",
			"\t\t\texpressions.addObject(database.synchronizationFactory()._expressionForString(parts[0] + parts[1] + parts[2] + parts[3] + parts[4]));",
			"\t\t}",
			"\t\treturn executeAllOrNone(database, expressions);",
			"\t}"));

	/**
	 * The method that {@link #DROP_PRIMARY_KEY_SUPPORT_METHOD},
	 * {@link #RENAME_PRIMARY_KEY_CONSTRAINT_METHOD} and
	 * {@link #MOVE_PRIMARY_KEY_SUPPORT_METHOD} call to give the database's
	 * plugin a table with its primary key, indented for a class, after an empty
	 * line.
	 */
	private static final List<String> PRIMARY_KEY_ENTITY_GROUP_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Returns a table, under a name, with its primary key, as the entity group that the database's plugin",
			"\t * gives the statements for its primary key for.",
			"\t */",
			"\tprivate static NSArray<EOEntity> primaryKeyEntityGroup(ERXMigrationTable table, String name, NSArray<ERXMigrationColumn> primaryKey) {",
			"\t\tEOEntity entity = table._blankEntity();",
			"\t\tentity.setExternalName(name);",
			"\t\tNSMutableArray<EOAttribute> attributes = new NSMutableArray<EOAttribute>();",
			"\t\tfor (ERXMigrationColumn column : primaryKey) {",
			"\t\t\tattributes.addObject(column._newAttribute(entity));",
			"\t\t}",
			"\t\tentity.setPrimaryKeyAttributes(attributes);",
			"\t\treturn new NSArray<EOEntity>(entity);",
			"\t}"));

	/**
	 * The method that each of the others calls to run its statements, indented
	 * for a class, after an empty line. A statement of PostgreSQL's plugin that
	 * drops a sequence fails if there is none, as for a primary key of two
	 * columns, as does the rename of a constraint or an index that has the new
	 * name already, and a statement that fails there fails every one after it
	 * in the transaction, hence the savepoint. On a database whose statements
	 * of this kind end the transaction, such as H2, the savepoint is gone once
	 * one has failed, and rolling back to it fails too, which matters as
	 * little. It returns false if one failed, for {@link #RENAME_TABLE_METHOD}
	 * and {@link #RENAME_FOREIGN_KEY_METHOD}, which then try another.
	 */
	private static final List<String> EXECUTE_ALL_OR_NONE_METHOD = Collections.unmodifiableList(Arrays.asList(
			"",
			"\t/**",
			"\t * Runs statements, if there are any, and undoes them if one fails, as when there is nothing to drop or",
			"\t * rename, so that it fails neither the migration nor, as on PostgreSQL, the rest of its transaction.",
			"\t * Returns false if one failed.",
			"\t */",
			"\tprivate static boolean executeAllOrNone(ERXMigrationDatabase database, NSArray<EOSQLExpression> expressions) throws SQLException {",
			"\t\tif (expressions == null || expressions.count() == 0 || !(database.adaptorChannel().adaptorContext() instanceof JDBCContext)) {",
			"\t\t\treturn true;",
			"\t\t}",
			"\t\tConnection connection = ((JDBCContext) database.adaptorChannel().adaptorContext()).connection();",
			"\t\tSavepoint savepoint = connection.getAutoCommit() || !connection.getMetaData().supportsSavepoints() ? null : connection.setSavepoint();",
			"\t\ttry {",
			"\t\t\tERXJDBCUtilities.executeUpdateScript(database.adaptorChannel(), ERXMigrationDatabase._stringsForExpressions(expressions));",
			"\t\t\treturn true;",
			"\t\t} catch (RuntimeException e) {",
			"\t\t\tif (savepoint != null) {",
			"\t\t\t\ttry {",
			"\t\t\t\t\tconnection.rollback(savepoint);",
			"\t\t\t\t} catch (SQLException ended) {",
			"\t\t\t\t\t// The statement ended the transaction, as on H2, and the savepoint with it.",
			"\t\t\t\t}",
			"\t\t\t}",
			"\t\t\treturn false;",
			"\t\t}",
			"\t}"));

	/**
	 * How wide a gap's comment is, counting a tab as four columns.
	 */
	private static final int COMMENT_WIDTH = 110;

	private static final String INDENT = "\t\t";

	/**
	 * What a migration leaves to decide.
	 */
	static final class Gap {
		private final String table;

		private final String entity;

		private final String object;

		private final String message;

		Gap(String table, String entity, String object, String message) {
			this.table = table;
			this.entity = entity;
			this.object = object;
			this.message = message;
		}

		/**
		 * Returns the table it is in.
		 */
		String getTable() {
			return table;
		}

		/**
		 * Returns the first entity that maps the table, or null.
		 */
		String getEntity() {
			return entity;
		}

		/**
		 * Returns what it is about, such as {@code column isbn}.
		 */
		String getObject() {
			return object;
		}

		/**
		 * Returns what is left to decide.
		 */
		String getMessage() {
			return message;
		}
	}

	private final Schema before;

	private final Schema after;

	private final List<String> lines = new ArrayList<>();

	private final List<Gap> gaps = new ArrayList<>();

	private final Set<String> imports = new TreeSet<>();

	private final List<String> changes = new ArrayList<>();

	/**
	 * The tables and columns that the calls drop, as {@code table} or
	 * {@code table.column}.
	 */
	private final List<String> droppedNames = new ArrayList<>();

	/**
	 * Why each name in the model's keep list that does nothing does nothing.
	 */
	private final List<String> keepWarnings = new ArrayList<>();

	/**
	 * The other models whose tables the calls need, with those tables' names.
	 */
	private final Map<String, Set<String>> needed = new TreeMap<>();

	/**
	 * Each table's variable, by the table's name without case, once declared.
	 */
	private final Map<String, String> declared = new HashMap<>();

	private final Set<String> variables = new HashSet<>();

	/**
	 * Whether a call drops a table's primary key support.
	 */
	private boolean dropsPrimaryKeySupport;

	/**
	 * Whether a call moves a renamed table's primary key support.
	 */
	private boolean movesPrimaryKeySupport;

	/**
	 * Whether a call renames a renamed table's primary key constraint.
	 */
	private boolean renamesPrimaryKeyConstraint;

	/**
	 * Whether a call renames the constraint and the index of a foreign key.
	 */
	private boolean renamesForeignKeys;

	/**
	 * Whether a call renames a table that stays in its schema, or in none.
	 */
	private boolean renamesTables;

	/**
	 * The earlier version's tables that an entity renamed, and the names they
	 * now have, by the old name without case.
	 */
	private final Map<String, String> renamedTables = new TreeMap<>();

	/**
	 * The renamed columns of each table, by the table's name now and the
	 * column's old name, without case.
	 */
	private final Map<String, Map<String, String>> renamedColumns = new HashMap<>();

	/**
	 * The entity of the table whose calls are being written, for gaps.
	 */
	private String entity;

	/**
	 * Constructor, which writes the calls.
	 *
	 * @param before the earlier version's tables
	 * @param after the tables now
	 */
	MigrationWriter(Schema before, Schema after) {
		this.before = before;
		this.after = after;
		write();
	}

	/**
	 * Returns the lines of the method's body, each indented for a method in a
	 * class, or empty.
	 */
	List<String> getLines() {
		return lines;
	}

	/**
	 * Returns the gaps, in the order the lines have them.
	 */
	List<Gap> getGaps() {
		return gaps;
	}

	/**
	 * Returns the lines of the methods that the method's body calls, each
	 * indented for a class, after an empty line, or empty: the one that renames
	 * a table, the one that drops a dropped table's primary key support, the
	 * one that renames a renamed table's primary key constraint, the one that
	 * moves its support, the one that renames a foreign key's constraint and
	 * index, and those that they call.
	 */
	List<String> getMethodLines() {
		List<String> methods = new ArrayList<>();
		if (renamesTables) {
			methods.addAll(RENAME_TABLE_METHOD);
		}
		if (dropsPrimaryKeySupport) {
			methods.addAll(DROP_PRIMARY_KEY_SUPPORT_METHOD);
		}
		if (renamesPrimaryKeyConstraint) {
			methods.addAll(RENAME_PRIMARY_KEY_CONSTRAINT_METHOD);
		}
		if (movesPrimaryKeySupport) {
			methods.addAll(MOVE_PRIMARY_KEY_SUPPORT_METHOD);
		}
		if (dropsPrimaryKeySupport || renamesPrimaryKeyConstraint || movesPrimaryKeySupport) {
			methods.addAll(PRIMARY_KEY_ENTITY_GROUP_METHOD);
		}
		if (renamesForeignKeys) {
			methods.addAll(RENAME_FOREIGN_KEY_METHOD);
		}
		if (renamesTables || renamesForeignKeys) {
			methods.addAll(REPLACE_FOREIGN_KEYS_METHOD);
		}
		if (!methods.isEmpty()) {
			methods.addAll(EXECUTE_ALL_OR_NONE_METHOD);
		}
		return methods;
	}

	/**
	 * Returns the names of the methods that the method's body calls, of those
	 * that {@link #getMethodLines()} has, or empty.
	 */
	List<String> getMethods() {
		List<String> methods = new ArrayList<>();
		if (renamesTables) {
			methods.add(RENAME_TABLE);
		}
		if (dropsPrimaryKeySupport) {
			methods.add(DROP_PRIMARY_KEY_SUPPORT);
		}
		if (renamesPrimaryKeyConstraint) {
			methods.add(RENAME_PRIMARY_KEY_CONSTRAINT);
		}
		if (movesPrimaryKeySupport) {
			methods.add(MOVE_PRIMARY_KEY_SUPPORT);
		}
		if (renamesForeignKeys) {
			methods.add(RENAME_FOREIGN_KEY);
		}
		return methods;
	}

	/**
	 * Returns the classes the lines use, with those of the methods they call,
	 * which a migration imports.
	 */
	Set<String> getImports() {
		return imports;
	}

	/**
	 * Returns a sentence for each change, in the order of the lines.
	 */
	List<String> getChanges() {
		return changes;
	}

	/**
	 * Returns whether the tables changed.
	 */
	boolean hasChanges() {
		return !changes.isEmpty();
	}

	/**
	 * Returns the tables and columns that the calls drop, as {@code table} or
	 * {@code table.column}, which the model could keep instead.
	 */
	List<String> getDropped() {
		return droppedNames;
	}

	/**
	 * Returns why each name in the model's {@code eogen.keep} list that does
	 * nothing does nothing: the model still maps it, or the earlier version
	 * neither maps nor keeps it.
	 */
	List<String> getKeepWarnings() {
		return keepWarnings;
	}

	/**
	 * Returns the other models whose tables the calls need, by name, with the
	 * names of those tables.
	 */
	Map<String, Set<String>> getNeededModels() {
		return needed;
	}

	private void write() {
		Map<String, Table> beforeTables = before.getTables();
		Map<String, Table> afterTables = after.getTables();
		Set<String> created = new TreeSet<>(afterTables.keySet());
		created.removeAll(beforeTables.keySet());
		Set<String> dropped = new TreeSet<>(beforeTables.keySet());
		dropped.removeAll(afterTables.keySet());
		// A table that the earlier version kept, and that an entity maps again,
		// is there already, and one that the model keeps stays as it is.
		created.removeIf(before::keepsTable);
		dropped.removeIf(after::keepsTable);
		warnOfKeeps();
		for (Map.Entry<String, String> entity : new TreeMap<>(after.getEntityTables()).entrySet()) {
			String oldKey = before.getEntityTables().get(entity.getKey());
			String newKey = entity.getValue();
			if (oldKey != null && !oldKey.equals(newKey) && dropped.contains(oldKey) && created.contains(newKey) && beforeTables.get(oldKey).isOwned() && afterTables.get(newKey).isOwned()) {
				renamedTables.put(oldKey, afterTables.get(newKey).getName());
				dropped.remove(oldKey);
				created.remove(newKey);
			}
		}
		// Each table that changes, with its earlier version: an empty one for a
		// partial entity's columns that are new, and the other way round.
		Map<String, Table[]> pairs = new TreeMap<>();
		for (Map.Entry<String, Table> table : afterTables.entrySet()) {
			String key = table.getKey();
			if (beforeTables.containsKey(key)) {
				pairs.put(key, new Table[] { beforeTables.get(key), table.getValue() });
			} else if (renamedTables.containsValue(table.getValue().getName())) {
				for (Map.Entry<String, String> rename : renamedTables.entrySet()) {
					if (rename.getValue().equals(table.getValue().getName())) {
						pairs.put(key, new Table[] { beforeTables.get(rename.getKey()), table.getValue() });
					}
				}
			} else if (!table.getValue().isOwned()) {
				pairs.put(key, new Table[] { new Table(table.getValue().getName(), table.getValue().getVariable()), table.getValue() });
				created.remove(key);
			}
		}
		for (String key : new ArrayList<>(dropped)) {
			Table table = beforeTables.get(key);
			if (!table.isOwned()) {
				pairs.put(key, new Table[] { table, new Table(table.getName(), table.getVariable()) });
				dropped.remove(key);
			}
		}
		for (Map.Entry<String, Table[]> pair : pairs.entrySet()) {
			renamedColumns.put(pair.getKey(), renameColumns(pair.getValue()[0], pair.getValue()[1]));
		}
		Map<String, List<ForeignKey>> foreignKeys = new TreeMap<>();
		for (Map.Entry<String, Table[]> pair : pairs.entrySet()) {
			List<ForeignKey> added = alter(pair.getKey(), pair.getValue()[0], pair.getValue()[1]);
			if (!added.isEmpty()) {
				foreignKeys.put(pair.getKey(), added);
			}
		}
		for (String key : created) {
			Table table = afterTables.get(key);
			create(key, table);
			if (!table.getForeignKeys().isEmpty()) {
				foreignKeys.put(key, new ArrayList<>(table.getForeignKeys()));
			}
		}
		for (Map.Entry<String, List<ForeignKey>> table : foreignKeys.entrySet()) {
			addForeignKeys(table.getKey(), afterTables.get(table.getKey()), table.getValue());
		}
		// The tables that go: the earlier version's, and those that it kept and
		// the model now neither maps nor keeps, which go by name.
		Map<String, Table> drops = new TreeMap<>();
		for (String key : dropped) {
			drops.put(key, beforeTables.get(key));
		}
		for (Schema.Kept kept : before.getKept().values()) {
			String key = Schema.key(kept.getTable());
			if (kept.getColumn() == null && !afterTables.containsKey(key) && !after.keepsTable(key)) {
				drops.putIfAbsent(key, new Table(kept.getTable(), null));
			}
		}
		for (Map.Entry<String, Table> drop : drops.entrySet()) {
			drop(drop.getKey(), drop.getValue(), !dropped.contains(drop.getKey()), created);
		}
		if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
			lines.remove(lines.size() - 1);
		}
		// A partial entity's columns change another model's table.
		for (String key : declared.keySet()) {
			Table table = afterTables.containsKey(key) ? afterTables.get(key) : beforeTables.get(key);
			if (table != null && !table.isOwned()) {
				need(table.getCreator(), table.getName());
			}
		}
	}

	/**
	 * Notes that the calls need a table of a model, unless it is this one.
	 */
	private void need(String model, String table) {
		if (model != null && !model.equals(after.getModel())) {
			needed.computeIfAbsent(model, name -> new TreeSet<>()).add(table);
		}
	}

	/**
	 * Returns the columns of a table that an attribute keeps while its column's
	 * name changes, unless the model keeps the old column: by the old name
	 * without case, the new name.
	 */
	private Map<String, String> renameColumns(Table before, Table after) {
		Map<String, String> renames = new LinkedHashMap<>();
		for (Map.Entry<String, String> attribute : new TreeMap<>(after.getAttributeColumns()).entrySet()) {
			String oldKey = before.getAttributeColumns().get(attribute.getKey());
			String newKey = attribute.getValue();
			if (oldKey != null && !oldKey.equals(newKey) && !after.getColumns().containsKey(oldKey) && !before.getColumns().containsKey(newKey) && !renames.containsKey(oldKey)
					&& !renames.containsValue(after.getColumns().get(newKey).getName()) && !this.after.keepsColumn(after.getName(), oldKey)) {
				renames.put(oldKey, after.getColumns().get(newKey).getName());
			}
		}
		return renames;
	}

	/**
	 * Notes each name in the model's keep list that does nothing: one that the
	 * model still maps, or that the earlier version neither maps nor keeps, so
	 * that eogen can't tell what it is.
	 */
	private void warnOfKeeps() {
		String names = after.getModel() + "'s " + Schema.KEEP + " names ";
		for (Map.Entry<String, String> mapped : after.getMappedKeeps().entrySet()) {
			keepWarnings.add(names + mapped.getKey() + ", but " + mapped.getValue() + " still maps it, so it does nothing.");
		}
		if (before.getTables().isEmpty() && before.getKept().isEmpty()) {
			// There is no earlier version to know them by, as for a model's
			// first migration.
			return;
		}
		for (Schema.Kept kept : after.getKept().values()) {
			Table table = before.getTables().get(Schema.key(kept.getTable()));
			boolean known = kept.getColumn() == null ? table != null || before.keepsTable(kept.getTable())
					: table != null && table.getColumns().containsKey(Schema.key(kept.getColumn())) || before.keepsColumn(kept.getTable(), kept.getColumn());
			if (!known) {
				keepWarnings.add(names + kept.getName() + ", but the earlier version of " + after.getModel() + " neither maps nor keeps it, so it does nothing.");
			}
		}
	}

	/**
	 * Returns whether a foreign key from a table stays because the model keeps
	 * its destination, or one of its columns.
	 */
	private boolean kept(String table, ForeignKey foreignKey) {
		return after.keepsTable(foreignKey.getDestinationTable()) || keepsAny(table, foreignKey.getSourceColumns());
	}

	/**
	 * Returns whether the model keeps any of a table's columns.
	 */
	private boolean keepsAny(String table, List<String> columns) {
		for (String column : columns) {
			if (after.keepsColumn(table, column)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Writes the changes to a table that both versions have.
	 *
	 * @return the foreign keys it gains, which come once every table exists
	 */
	private List<ForeignKey> alter(String key, Table before, Table after) {
		List<Runnable> statements = new ArrayList<>();
		String oldName = before.getName();
		boolean renamed = !Schema.key(oldName).equals(key);
		Map<String, String> columnRenames = renamedColumns.get(key);
		String variable = variable(key, after.getVariable());
		entity = firstEntity(after, before);

		// The earlier version's foreign keys, each with its tables and columns
		// renamed, under the names they now have.
		Map<ForeignKey, ForeignKey> renamedForeignKeys = new LinkedHashMap<>();
		for (ForeignKey foreignKey : before.getForeignKeys()) {
			String destination = renamedTables.getOrDefault(Schema.key(foreignKey.getDestinationTable()), foreignKey.getDestinationTable());
			Map<String, String> destinationRenames = renamedColumns.getOrDefault(Schema.key(destination), Collections.<String, String>emptyMap());
			renamedForeignKeys.putIfAbsent(foreignKey, foreignKey.renamed(renamedTables, columnRenames, destinationRenames));
		}
		Set<ForeignKey> oldForeignKeys = new LinkedHashSet<>(renamedForeignKeys.values());
		for (ForeignKey foreignKey : oldForeignKeys) {
			if (!after.getForeignKeys().contains(foreignKey) && !kept(key, foreignKey)) {
				statements.add(() -> {
					change("Drops the foreign key from " + describe(after.getName(), foreignKey.getSourceColumns()) + " to " + describe(foreignKey.getDestinationTable(), foreignKey.getDestinationColumns()) + ".");
					gap(after.getName(), "foreign key " + foreignKey.getRelationship(), "Wonder has no call to drop the foreign key from " + describe(after.getName(), foreignKey.getSourceColumns()) + " to "
							+ describe(foreignKey.getDestinationTable(), foreignKey.getDestinationColumns()) + ".", "Drop it with SQL, or delete this line if the database has none, or drops it with its column.");
				});
			}
		}
		List<Index> newIndexes = new ArrayList<>();
		for (Index index : after.getIndexes().values()) {
			Index old = before.getIndexes().get(Schema.key(index.getName()));
			if (old == null || !renamedIndex(old, columnRenames).same(index)) {
				newIndexes.add(index);
			}
		}
		for (Index index : before.getIndexes().values()) {
			Index current = after.getIndexes().get(Schema.key(index.getName()));
			// An index of a kept column stays with it.
			if (current == null ? !keepsAny(key, index.getColumns()) : !renamedIndex(index, columnRenames).same(current)) {
				statements.add(() -> {
					change("Drops the index " + index.getName() + " from " + after.getName() + ".");
					gap(after.getName(), "index " + index.getName(), "Wonder has no call to drop the index " + index.getName() + " from " + after.getName() + ".",
							"Drop it with SQL, or delete this line if the database has none.");
				});
			}
		}
		for (Map.Entry<String, String> rename : columnRenames.entrySet()) {
			String old = before.getColumns().get(rename.getKey()).getName();
			statements.add(() -> {
				change("Renames " + old + " in " + after.getName() + " to " + rename.getValue() + ".");
				statement(variable + ".existingColumnNamed(" + literal(old) + ").renameTo(" + literal(rename.getValue()) + ");");
			});
		}
		// The plugin may name a foreign key's constraint and index after its
		// table and columns, which their renames leave as they were.
		for (Map.Entry<ForeignKey, ForeignKey> foreignKey : renamedForeignKeys.entrySet()) {
			if (renamed || renamesColumns(foreignKey.getKey(), foreignKey.getValue())) {
				statements.add(() -> renameForeignKey(variable, oldName, foreignKey.getKey(), foreignKey.getValue()));
			}
		}
		// A column that the earlier version kept, and that an attribute maps
		// again, is there already.
		List<Column> added = new ArrayList<>();
		for (Map.Entry<String, Column> column : after.getColumns().entrySet()) {
			if (!before.getColumns().containsKey(column.getKey()) && !columnRenames.containsValue(column.getValue().getName()) && !this.before.keepsColumn(oldName, column.getKey())) {
				added.add(column.getValue());
			}
		}
		// A column that the model keeps stays, but one that doesn't allow null
		// needs a value in every row inserted, which the application no longer
		// gives it.
		List<Column> removed = new ArrayList<>();
		List<Column> keptNotNull = new ArrayList<>();
		for (Map.Entry<String, Column> column : before.getColumns().entrySet()) {
			if (!after.getColumns().containsKey(column.getKey()) && !columnRenames.containsKey(column.getKey())) {
				if (!this.after.keepsColumn(key, column.getKey())) {
					removed.add(column.getValue());
				} else if (!column.getValue().isAllowsNull() && column.getValue().getDefaultValue() == null) {
					keptNotNull.add(column.getValue());
				}
			}
		}
		// One that the earlier version kept, and that the model now neither
		// maps nor keeps, goes by name.
		for (Schema.Kept kept : this.before.getKept().values()) {
			if (kept.getColumn() != null && Schema.key(kept.getTable()).equals(Schema.key(oldName)) && !after.getColumns().containsKey(Schema.key(kept.getColumn()))
					&& !this.after.keepsColumn(key, kept.getColumn())) {
				removed.add(new Column(kept.getColumn(), null, null, null, null, null, null, null, true, null));
			}
		}
		for (Column column : added) {
			statements.add(() -> {
				change("Adds " + column.getName() + " to " + after.getName() + ".");
				addColumn(variable, after.getName(), column);
			});
		}
		for (Map.Entry<String, Column> column : after.getColumns().entrySet()) {
			Column old = before.getColumns().get(column.getKey());
			if (old == null) {
				for (Map.Entry<String, String> rename : columnRenames.entrySet()) {
					if (rename.getValue().equals(column.getValue().getName())) {
						old = before.getColumns().get(rename.getKey());
					}
				}
			}
			if (old != null && (old.getType() != column.getValue().getType() || !old.sameType(column.getValue()) || old.isAllowsNull() != column.getValue().isAllowsNull())) {
				Column previous = old;
				statements.add(() -> changeColumn(variable, after.getName(), previous, column.getValue()));
			}
		}
		for (Column column : removed) {
			statements.add(() -> {
				change("Removes " + column.getName() + " from " + after.getName() + ".");
				droppedNames.add(after.getName() + "." + column.getName());
				if (!added.isEmpty()) {
					List<String> names = new ArrayList<>();
					for (Column candidate : added) {
						names.add(candidate.getName());
					}
					String renameTo = names.size() == 1 ? names.get(0) : "<new>";
					// The foreign keys from the column that a rename keeps, where
					// the model has the same from a new column.
					List<ForeignKey> staying = new ArrayList<>();
					for (ForeignKey foreignKey : oldForeignKeys) {
						if (Schema.keys(foreignKey.getSourceColumns()).contains(Schema.key(column.getName())) && !kept(key, foreignKey)) {
							for (String name : names) {
								if (after.getForeignKeys().contains(foreignKey.renamed(Collections.<String, String>emptyMap(), Collections.singletonMap(Schema.key(column.getName()), name),
										Collections.<String, String>emptyMap()))) {
									staying.add(foreignKey);
									break;
								}
							}
						}
					}
					String keep = staying.isEmpty() ? ""
							: staying.size() == 1 ? ", and keep its foreign key, rather than drop it and add " + (names.size() == 1 ? "the one from " + names.get(0) : "another")
									: ", and keep its foreign keys, rather than drop them and add " + (names.size() == 1 ? "those from " + names.get(0) : "others");
					gap(after.getName(), "column " + column.getName(), (names.size() == 1 ? "Is " + names.get(0) + ", a new column in " + after.getName() + ", "
							: "Is one of " + String.join(", ", names) + ", new columns in " + after.getName() + ", ") + column.getName() + " renamed?",
							"Then rename it, with " + variable + ".existingColumnNamed(" + literal(column.getName()) + ").renameTo(" + literal(renameTo) + "), rather than delete it and add "
									+ (names.size() == 1 ? names.get(0) : "the other") + keep + "." + renameForeignKeysByHand(after.getName(), column.getName(), renameTo, staying)
									+ " Either way, delete this line.");
				}
				statement(variable + ".existingColumnNamed(" + literal(column.getName()) + ").delete();");
			});
		}
		String model = this.after.getModel();
		for (Column column : keptNotNull) {
			statements.add(() -> {
				change("Lets " + column.getName() + " in " + after.getName() + " be null, as " + model + " keeps it.");
				gap(after.getName(), "column " + column.getName(), model + " keeps " + column.getName() + " in " + after.getName() + ", which doesn't allow null, so the application can't insert a row into "
						+ after.getName() + " unless the column has a default.", "Let it allow null, as the next line does, or give it a default instead. Either way, delete this line.");
				statement(variable + ".existingColumnNamed(" + literal(column.getName()) + ").setAllowsNull(ALLOWS_NULL);");
			});
		}
		if (before.isOwned() && after.isOwned() && !before.getPrimaryKey().isEmpty() && !after.getPrimaryKey().isEmpty()) {
			List<String> oldKey = new ArrayList<>();
			for (String column : before.getPrimaryKey()) {
				oldKey.add(columnRenames.getOrDefault(Schema.key(column), column));
			}
			if (!Schema.keys(oldKey).equals(Schema.keys(after.getPrimaryKey()))) {
				statements.add(() -> {
					change("Changes the primary key of " + after.getName() + ".");
					gap(after.getName(), "primary key", "The primary key of " + after.getName() + " changes from (" + String.join(", ", before.getPrimaryKey()) + ") to ("
							+ String.join(", ", after.getPrimaryKey()) + ").", "Change it, then delete this line.");
				});
			}
		}
		for (Index index : newIndexes) {
			statements.add(() -> addIndex(variable, after.getName(), index));
		}
		if (!statements.isEmpty() || renamed) {
			declare(key, variable, "database.existingTableNamed(" + literal(oldName) + ")");
			if (renamed) {
				change("Renames " + oldName + " to " + after.getName() + ".");
				renameTable(variable, oldName, after.getName());
				if (!before.getPrimaryKey().isEmpty()) {
					renamePrimaryKeyConstraint(variable, before);
					movePrimaryKeySupport(variable, before);
				}
			}
			for (Runnable statement : statements) {
				statement.run();
			}
			lines.add("");
		}
		List<ForeignKey> newForeignKeys = new ArrayList<>();
		for (ForeignKey foreignKey : after.getForeignKeys()) {
			if (!oldForeignKeys.contains(foreignKey)) {
				newForeignKeys.add(foreignKey);
			}
		}
		return newForeignKeys;
	}

	private static Index renamedIndex(Index index, Map<String, String> columnRenames) {
		List<String> columns = new ArrayList<>();
		for (String column : index.getColumns()) {
			columns.add(columnRenames.getOrDefault(Schema.key(column), column));
		}
		return new Index(index.getName(), index.getConstraint(), columns);
	}

	/**
	 * Writes a new table, with its columns, primary key and indexes.
	 */
	private void create(String key, Table table) {
		change("Creates " + table.getName() + ".");
		entity = firstEntity(table, table);
		String variable = variable(key, table.getVariable());
		declare(key, variable, "database.newTableNamed(" + literal(table.getName()) + ")");
		for (Column column : table.getColumns().values()) {
			if (column.getType() == null) {
				gap(table.getName(), "column " + column.getName(), "eogen can't tell which column to make for " + describeAttribute(column) + ".",
						"Make " + column.getName() + ", then delete this line.");
			} else {
				statement(variable + "." + call(column, column.isAllowsNull(), column.getType().defaultValue(column.getDefaultValue(), imports)) + ";");
			}
		}
		statement(variable + ".create();");
		if (!table.getPrimaryKey().isEmpty()) {
			List<String> columns = new ArrayList<>();
			for (String column : table.getPrimaryKey()) {
				columns.add(literal(column));
			}
			statement(variable + ".setPrimaryKey(" + String.join(", ", columns) + ");");
		}
		for (Index index : table.getIndexes().values()) {
			addIndex(variable, table.getName(), index);
		}
		lines.add("");
	}

	/**
	 * Writes a column for a table that may have rows.
	 */
	private void addColumn(String variable, String table, Column column) {
		ColumnType type = column.getType();
		if (type == null) {
			gap(table, "column " + column.getName(), "eogen can't tell which column to make for " + describeAttribute(column) + ".",
					"Add " + column.getName() + ", then delete this line.");
			return;
		}
		String defaultValue = type.defaultValue(column.getDefaultValue(), imports);
		if (column.isAllowsNull() || defaultValue != null) {
			statement(variable + "." + call(column, column.isAllowsNull(), defaultValue) + ";");
		} else if (type.takesDefault()) {
			comment(table + " may have rows, which need a value for " + column.getName() + ", a new column that doesn't allow null. Replace " + GAP + " with it.");
			gaps.add(new Gap(table, entity, "column " + column.getName(), table + " may have rows, which need a value for " + column.getName() + ", a new column that doesn't allow null."));
			statement(variable + "." + call(column, false, GAP) + ";");
		} else {
			statement(variable + "." + call(column, true, null) + ";");
			gap(table, "column " + column.getName(), table + " may have rows, which need a value for " + column.getName() + ", a new column that doesn't allow null.",
					"Set it, then delete this line.");
			statement(variable + ".existingColumnNamed(" + literal(column.getName()) + ").setAllowsNull(NOT_NULL);");
		}
	}

	/**
	 * Writes the changes to a column: its type, its width, precision and scale,
	 * and whether it allows null.
	 */
	private void changeColumn(String variable, String table, Column before, Column after) {
		String existing = variable + ".existingColumnNamed(" + literal(after.getName()) + ")";
		if (before.getType() != after.getType() || (after.getType() == null && !before.sameType(after))) {
			change("Changes the type of " + after.getName() + " in " + table + ".");
			String suggestion = "";
			if (after.getType() != null && after.getType().getJdbcType() != null) {
				imports.add("java.sql.Types");
				suggestion = ", such as with " + existing + ".setDataType(Types." + after.getType().getJdbcType() + ", " + after.getScale() + ", " + after.getPrecision() + ", "
						+ after.getWidth() + ", null)";
			}
			gap(table, "column " + after.getName(), after.getName() + " in " + table + " changes from " + describe(before) + " to " + describe(after) + ".",
					"Change it" + suggestion + ", converting its values if need be, then delete this line.");
		} else if (!before.sameType(after)) {
			ColumnType type = after.getType();
			imports.add("java.sql.Types");
			if (type.getArguments() == ColumnType.Arguments.WIDTH) {
				change("Changes the width of " + after.getName() + " in " + table + " to " + after.getWidth() + ".");
				statement(existing + ".setWidthType(Types." + type.getJdbcType() + ", " + after.getWidth() + ", null);");
			} else {
				change("Changes the precision and scale of " + after.getName() + " in " + table + " to " + after.getPrecision() + ", " + after.getScale() + ".");
				statement(existing + ".setNumericType(Types." + type.getJdbcType() + ", " + after.getScale() + ", " + after.getPrecision() + ", null);");
			}
		}
		if (before.isAllowsNull() && !after.isAllowsNull()) {
			change("Makes " + after.getName() + " in " + table + " not allow null.");
			gap(table, "column " + after.getName(), "The rows of " + table + " where " + after.getName() + " is null need a value before it can be made not to allow null.",
					"Set it, or delete this line if there are none.");
			statement(existing + ".setAllowsNull(NOT_NULL);");
		} else if (!before.isAllowsNull() && after.isAllowsNull()) {
			change("Lets " + after.getName() + " in " + table + " be null.");
			statement(existing + ".setAllowsNull(ALLOWS_NULL);");
		}
	}

	/**
	 * Writes an index, or a gap for one that Wonder can't make.
	 */
	private void addIndex(String variable, String table, Index index) {
		change("Adds the index " + index.getName() + " to " + table + ".");
		if (!index.isPlain()) {
			gap(table, "index " + index.getName(), "Wonder can't make the " + index.getConstraint().getExternalName() + " index " + index.getName() + " on " + describe(table, index.getColumns()) + ".",
					"Make it with SQL, then delete this line.");
			return;
		}
		String method = index.isUnique() ? "addUniqueIndex" : "addIndex";
		if (index.getColumns().size() == 1) {
			statement(variable + "." + method + "(" + literal(index.getName()) + ", " + literal(index.getColumns().get(0)) + ");");
		} else {
			imports.add("er.extensions.jdbc.ERXSQLHelper.ColumnIndex");
			List<String> columns = new ArrayList<>();
			for (String column : index.getColumns()) {
				columns.add("new ColumnIndex(" + literal(column) + ")");
			}
			statement(variable + "." + method + "(" + literal(index.getName()) + ", " + String.join(", ", columns) + ");");
		}
	}

	/**
	 * Writes the foreign keys that a table gains.
	 */
	private void addForeignKeys(String key, Table table, List<ForeignKey> foreignKeys) {
		entity = firstEntity(table, table);
		String variable = declared.get(key);
		if (variable == null) {
			variable = variable(key, table.getVariable());
			declare(key, variable, "database.existingTableNamed(" + literal(table.getName()) + ")");
		}
		for (ForeignKey foreignKey : foreignKeys) {
			need(foreignKey.getDestinationModel(), foreignKey.getDestinationTable());
			change("Adds a foreign key from " + describe(table.getName(), foreignKey.getSourceColumns()) + " to " + describe(foreignKey.getDestinationTable(), foreignKey.getDestinationColumns()) + ".");
			if (foreignKey.getSourceColumns().size() == 1) {
				statement(variable + ".addForeignKey(" + literal(foreignKey.getSourceColumns().get(0)) + ", " + literal(foreignKey.getDestinationTable()) + ", "
						+ literal(foreignKey.getDestinationColumns().get(0)) + ");");
			} else {
				imports.add("er.extensions.migration.ERXMigrationColumn");
				List<String> sources = new ArrayList<>();
				for (String column : foreignKey.getSourceColumns()) {
					sources.add(variable + ".existingColumnNamed(" + literal(column) + ")");
				}
				List<String> destinations = new ArrayList<>();
				for (String column : foreignKey.getDestinationColumns()) {
					destinations.add("database.existingColumnNamed(" + literal(foreignKey.getDestinationTable()) + ", " + literal(column) + ")");
				}
				statement(variable + ".addForeignKey(new ERXMigrationColumn[] { " + String.join(", ", sources) + " }, new ERXMigrationColumn[] { " + String.join(", ", destinations) + " });");
			}
		}
		lines.add("");
	}

	/**
	 * Writes a dropped table, after a gap if a new table may be it renamed, and
	 * then the drop of its primary key support, which Wonder's drop leaves.
	 *
	 * @param key the table's name without case
	 * @param table the table, as the earlier version has it
	 * @param byName whether the earlier version only kept it, so that all eogen
	 *        knows of it is its name
	 * @param created the new tables
	 */
	private void drop(String key, Table table, boolean byName, Set<String> created) {
		change("Drops " + table.getName() + ".");
		droppedNames.add(table.getName());
		entity = firstEntity(table, table);
		List<String> owned = new ArrayList<>();
		for (String name : created) {
			owned.add(after.getTables().get(name).getName());
		}
		if (!owned.isEmpty()) {
			String renameTo = owned.size() == 1 ? owned.get(0) : NEW_TABLE;
			String schema = schemaOnceRenamed(table.getName(), renameTo);
			// On PostgreSQL, renameTo can't rename a table in a schema.
			String inSchema = schema.isEmpty() && schemaOf(table.getName()).isEmpty() ? ""
					: ", or on PostgreSQL, whose rename takes a name without a schema, with the SQL " + series(moveByHand("TABLE", table.getName(), renameTo, schema));
			String byHand = renameByHand(table, byName, renameTo);
			gap(table.getName(), "table " + table.getName(), (owned.size() == 1 ? "Is " + owned.get(0) + ", a new table, " : "Is one of " + String.join(", ", owned) + ", new tables, ") + table.getName() + " renamed?",
					"Then rename it, with database.existingTableNamed(" + literal(table.getName()) + ").renameTo(" + literal(renameTo) + ")" + inSchema + ", and change its columns, rather than drop it and create "
							+ (owned.size() == 1 ? owned.get(0) : "the other") + "." + byHand + " Either way, delete this line.");
		}
		if (!byName && table.getPrimaryKey().isEmpty()) {
			statement("database.existingTableNamed(" + literal(table.getName()) + ").drop();");
		} else {
			// Of a table that the earlier version only kept, eogen can't tell
			// the primary key, which PostgreSQL's plugin, for one, doesn't need.
			String variable = variable(key, byName ? variableFor(table.getName()) : table.getVariable());
			declare(key, variable, "database.existingTableNamed(" + literal(table.getName()) + ")");
			statement(variable + ".drop();");
			StringBuilder call = new StringBuilder(DROP_PRIMARY_KEY_SUPPORT).append("(database, ").append(variable);
			for (String column : table.getPrimaryKey()) {
				call.append(", ").append(literal(column));
			}
			statement(call.append(");").toString());
			dropsPrimaryKeySupport = true;
			imports.addAll(PRIMARY_KEY_SUPPORT_IMPORTS);
		}
		lines.add("");
	}

	/**
	 * Returns what a dropped table's rename by hand would also rename, which
	 * Wonder renames the table without, as a sentence after a space, or empty:
	 * the database's plugin may name the primary key's constraint, and the
	 * constraints and indexes of the foreign keys, after the table, and look
	 * for the primary key's support by the table's name. Of a table that the
	 * earlier version only kept, eogen knows no more than its name, so it
	 * names them as PostgreSQL's plugin would for a primary key of a number.
	 * They are in the table's schema, which takes its constraints and indexes
	 * with it, but not its sequence, if it moves to another. On H2, the same
	 * SQL renames the constraints of the foreign keys, which WebObjects' own
	 * plugin names as PostgreSQL's does, and which H2 needs to be unique in
	 * the schema.
	 *
	 * @param table the table, as the earlier version has it
	 * @param byName whether the earlier version only kept it
	 * @param renameTo the name to rename it to
	 */
	private static String renameByHand(Table table, boolean byName, String renameTo) {
		String schema = schemaOnceRenamed(table.getName(), renameTo);
		String inSchema = schema.isEmpty() ? "" : schema + ".";
		List<String> statements = new ArrayList<>();
		boolean primaryKey = byName || !table.getPrimaryKey().isEmpty();
		if (primaryKey) {
			statements.add("ALTER TABLE " + renameTo + " RENAME CONSTRAINT " + constraint(table.getName()) + " TO " + constraint(renameTo));
		}
		Set<String> foreignKeys = new LinkedHashSet<>();
		if (byName) {
			List<String> source = Collections.singletonList("<source>");
			List<String> destination = Collections.singletonList("<destination>");
			foreignKeys.add("ALTER TABLE " + renameTo + " RENAME CONSTRAINT " + foreignKeyConstraint(table.getName(), source, destination) + " TO "
					+ foreignKeyConstraint(renameTo, source, destination));
			List<String> columns = Collections.singletonList("<columns>");
			foreignKeys.add("ALTER INDEX " + inSchema + index(table.getName(), columns) + " RENAME TO " + index(renameTo, columns));
		} else {
			for (ForeignKey foreignKey : table.getForeignKeys()) {
				foreignKeys.add("ALTER TABLE " + renameTo + " RENAME CONSTRAINT " + foreignKeyConstraint(table.getName(), foreignKey.getSourceColumns(), foreignKey.getDestinationColumns())
						+ " TO " + foreignKeyConstraint(renameTo, foreignKey.getSourceColumns(), foreignKey.getDestinationColumns()));
				foreignKeys.add("ALTER INDEX " + inSchema + index(table.getName(), foreignKey.getSourceColumns()) + " RENAME TO " + index(renameTo, foreignKey.getSourceColumns()));
			}
		}
		statements.addAll(foreignKeys);
		boolean support = byName || hasSequence(table);
		if (support) {
			List<String> sequence = moveByHand("SEQUENCE", sequence(table.getName()), sequence(renameTo), schema);
			sequence.set(sequence.size() - 1, sequence.get(sequence.size() - 1) + ", which the column's default follows");
			statements.addAll(sequence);
		}
		if (statements.isEmpty()) {
			return "";
		}
		String constraint = primaryKey ? (support ? "its primary key constraint and support" : "its primary key constraint") : null;
		String keys = byName ? "the constraint and index of each of its foreign keys"
				: foreignKeys.isEmpty() ? null : table.getForeignKeys().size() == 1 ? "its foreign key's constraint and index" : "its foreign keys' constraints and indexes";
		String renames = constraint == null ? keys : keys == null ? constraint : constraint + ", and " + keys + ",";
		// H2's migrations get WebObjects' own plugin, which names a foreign
		// key's constraint as PostgreSQL's does, but leaves the primary key's
		// unnamed, and makes no index.
		String renamed = !byName && table.getForeignKeys().size() == 1 ? "foreign key's constraint" : "foreign keys' constraints";
		String h2 = keys == null ? ""
				: " On H2, which needs a constraint's name to be unique in its schema, the same SQL renames the " + renamed + ", so that a new table under the old name can have its own.";
		return " Rename " + renames + " too, for which Wonder has no call: on PostgreSQL, with the SQL " + series(statements) + "." + h2;
	}

	/**
	 * Returns what a dropped column's rename by hand would also rename, which
	 * Wonder renames the column without, as a sentence after a space, or
	 * empty: PostgreSQL's plugin names the constraint of a foreign key after
	 * the table and the first column at each end, and its index after the
	 * table and the foreign key's columns. They are in the table's schema.
	 *
	 * @param table the table's name now
	 * @param column the column
	 * @param renameTo the name to rename it to
	 * @param foreignKeys the foreign keys from the column that a rename keeps,
	 *        with their tables and columns under the names they now have
	 */
	private static String renameForeignKeysByHand(String table, String column, String renameTo, List<ForeignKey> foreignKeys) {
		String schema = schemaOf(table);
		String inSchema = schema.isEmpty() ? "" : schema + ".";
		List<String> statements = new ArrayList<>();
		boolean constraints = false;
		for (ForeignKey foreignKey : foreignKeys) {
			List<String> columns = new ArrayList<>();
			for (String source : foreignKey.getSourceColumns()) {
				columns.add(Schema.key(source).equals(Schema.key(column)) ? renameTo : source);
			}
			String oldConstraint = foreignKeyConstraint(table, foreignKey.getSourceColumns(), foreignKey.getDestinationColumns());
			String newConstraint = foreignKeyConstraint(table, columns, foreignKey.getDestinationColumns());
			// Of a foreign key of more than one column, the others name the
			// index, but not the constraint.
			if (!oldConstraint.equals(newConstraint)) {
				statements.add("ALTER TABLE " + table + " RENAME CONSTRAINT " + oldConstraint + " TO " + newConstraint);
				constraints = true;
			}
			statements.add("ALTER INDEX " + inSchema + index(table, foreignKey.getSourceColumns()) + " RENAME TO " + index(table, columns));
		}
		if (statements.isEmpty()) {
			return "";
		}
		String renames = foreignKeys.size() == 1 ? (constraints ? "the foreign key's constraint and index" : "the foreign key's index")
				: (constraints ? "the foreign keys' constraints and indexes" : "the foreign keys' indexes");
		return " Rename " + renames + " too, for which Wonder has no call: on PostgreSQL, with the SQL " + series(statements) + ".";
	}

	/**
	 * Writes the rename of a table, by its variable: with
	 * {@link #RENAME_TABLE the migration's own method} for one that stays in
	 * its schema, or in none, and with Wonder's {@code renameTo} after a gap
	 * for one that moves to another schema, or into or out of one, which no
	 * call does on PostgreSQL: {@code renameTo} gives its rename a name with a
	 * schema, which it doesn't take, or one without, which keeps the table in
	 * its own.
	 *
	 * @param variable the table's variable
	 * @param oldName the table's old name
	 * @param newName its new name
	 */
	private void renameTable(String variable, String oldName, String newName) {
		if (Schema.key(schemaOf(oldName)).equals(Schema.key(schemaOf(newName)))) {
			statement(RENAME_TABLE + "(database, " + variable + ", " + literal(newName) + ");");
			renamesTables = true;
			imports.addAll(RENAME_TABLE_IMPORTS);
			return;
		}
		gap(newName, "table " + oldName, oldName + " moves to another schema, as " + newName + ", which Wonder's renameTo doesn't do on PostgreSQL, whose rename takes a name without a schema, "
				+ "and keeps a table in its own.", "The next line moves it where the database's rename takes a schema, as MySQL's does. On PostgreSQL, run the SQL "
						+ series(moveByHand("TABLE", oldName, newName, schemaOnceRenamed(oldName, newName))) + " instead, and then " + variable + "._setName(" + literal(newName)
						+ "). Either way, delete this line.");
		statement(variable + ".renameTo(" + literal(newName) + ");");
	}

	/**
	 * Returns the schema that a table is in once renamed by hand on
	 * PostgreSQL: the new name's, or for a new name without one, none if the
	 * old name has none either, and otherwise {@code <schema>}, for the one
	 * that the search path names first, which eogen can't tell. For
	 * {@link #NEW_TABLE}, which stands for one of several, it is the old name's.
	 */
	private static String schemaOnceRenamed(String oldName, String newName) {
		if (newName.equals(NEW_TABLE)) {
			return schemaOf(oldName);
		}
		if (!schemaOf(newName).isEmpty()) {
			return schemaOf(newName);
		}
		return schemaOf(oldName).isEmpty() ? "" : "<schema>";
	}

	/**
	 * Returns the SQL that renames a table or a sequence on PostgreSQL, whose
	 * {@code RENAME TO} takes a name without a schema, and keeps it in its
	 * own: {@code SET SCHEMA} first, if it moves to another.
	 *
	 * @param kind {@code TABLE} or {@code SEQUENCE}
	 * @param oldName its old name
	 * @param newName its new name
	 * @param schema the schema it is in once renamed, or empty for none
	 */
	private static List<String> moveByHand(String kind, String oldName, String newName, String schema) {
		List<String> statements = new ArrayList<>();
		String name = oldName;
		if (!Schema.key(schemaOf(oldName)).equals(Schema.key(schema))) {
			statements.add("ALTER " + kind + " " + oldName + " SET SCHEMA " + schema);
			name = schema + "." + unqualified(oldName);
		}
		if (!Schema.key(unqualified(oldName)).equals(Schema.key(unqualified(newName)))) {
			statements.add("ALTER " + kind + " " + name + " RENAME TO " + unqualified(newName));
		}
		return statements;
	}

	/**
	 * Returns a name's schema, without a full stop, or empty.
	 */
	private static String schemaOf(String name) {
		return name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : "";
	}

	/**
	 * Returns a name without its schema.
	 */
	private static String unqualified(String name) {
		return name.substring(name.lastIndexOf('.') + 1);
	}

	/**
	 * Returns items as a series, as {@code a, b and c}.
	 */
	private static String series(List<String> items) {
		return items.size() == 1 ? items.get(0) : String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
	}

	/**
	 * Writes the rename of a renamed table's primary key constraint, by its
	 * variable, right after the rename, while its primary key's columns have
	 * the names they had, which a plugin may name the constraint after too.
	 *
	 * @param variable the table's variable
	 * @param table the table, as the earlier version has it
	 */
	private void renamePrimaryKeyConstraint(String variable, Table table) {
		StringBuilder call = new StringBuilder(RENAME_PRIMARY_KEY_CONSTRAINT).append("(database, ").append(variable).append(", ").append(literal(table.getName()));
		for (String name : table.getPrimaryKey()) {
			call.append(", ").append(literal(name));
		}
		statement(call.append(");").toString());
		renamesPrimaryKeyConstraint = true;
		imports.addAll(PRIMARY_KEY_SUPPORT_IMPORTS);
		imports.addAll(RENAME_PRIMARY_KEY_CONSTRAINT_IMPORTS);
	}

	/**
	 * Writes the move of a renamed table's primary key support, by its variable,
	 * from its old name to its new one, right after the rename, while its
	 * primary key's columns have the names they had. Each comes with the
	 * {@code java.sql.Types} constant of its type, or {@code OTHER}, which
	 * {@code existingColumnNamed} gives a column, if eogen can't tell.
	 *
	 * @param variable the table's variable
	 * @param table the table, as the earlier version has it
	 */
	private void movePrimaryKeySupport(String variable, Table table) {
		StringBuilder call = new StringBuilder(MOVE_PRIMARY_KEY_SUPPORT).append("(database, ").append(variable).append(", ").append(literal(table.getName()));
		for (String name : table.getPrimaryKey()) {
			Column column = table.getColumns().get(Schema.key(name));
			ColumnType type = column == null ? null : column.getType();
			call.append(", ").append(literal(name)).append(", Types.").append(type == null || type.getJdbcType() == null ? "OTHER" : type.getJdbcType());
		}
		statement(call.append(");").toString());
		movesPrimaryKeySupport = true;
		imports.add("java.sql.Types");
		imports.addAll(PRIMARY_KEY_SUPPORT_IMPORTS);
	}

	/**
	 * Writes the rename of the constraint and the index that the database's
	 * plugin may have named for a foreign key of a table, by its variable, after
	 * the renames of the table and its columns: from the names after the
	 * table's old name and the columns at each end, as the earlier version has
	 * them, to the names after the table's name and the columns now, with its
	 * destination as it is now.
	 *
	 * @param variable the table's variable
	 * @param oldName the table's old name
	 * @param foreignKey the foreign key, as the earlier version has it
	 * @param renamed the foreign key, with its tables and columns under the
	 *        names they now have
	 */
	private void renameForeignKey(String variable, String oldName, ForeignKey foreignKey, ForeignKey renamed) {
		StringBuilder call = new StringBuilder(RENAME_FOREIGN_KEY).append("(database, ").append(variable).append(", ").append(literal(oldName)).append(", ")
				.append(strings(foreignKey.getSourceColumns())).append(", ").append(strings(renamed.getSourceColumns())).append(", ").append(literal(renamed.getDestinationTable()))
				.append(", ").append(strings(foreignKey.getDestinationColumns()));
		for (String column : renamed.getDestinationColumns()) {
			call.append(", ").append(literal(column));
		}
		statement(call.append(");").toString());
		renamesForeignKeys = true;
		imports.addAll(RENAME_FOREIGN_KEY_IMPORTS);
	}

	/**
	 * Returns whether a foreign key's columns, at either end, are renamed.
	 *
	 * @param foreignKey the foreign key, as the earlier version has it
	 * @param renamed the foreign key, with its tables and columns under the
	 *        names they now have
	 */
	private static boolean renamesColumns(ForeignKey foreignKey, ForeignKey renamed) {
		return !Schema.keys(foreignKey.getSourceColumns()).equals(Schema.keys(renamed.getSourceColumns()))
				|| !Schema.keys(foreignKey.getDestinationColumns()).equals(Schema.keys(renamed.getDestinationColumns()));
	}

	/**
	 * Returns an array of strings, as Java: {@code new String[] { "a", "b" }}.
	 */
	private static String strings(List<String> values) {
		List<String> literals = new ArrayList<>();
		for (String value : values) {
			literals.add(literal(value));
		}
		return "new String[] { " + String.join(", ", literals) + " }";
	}

	/**
	 * Returns whether PostgreSQL's plugin makes a sequence for a table's
	 * primary key, as it does for one column of numbers, or eogen can't tell.
	 */
	private static boolean hasSequence(Table table) {
		if (table.getPrimaryKey().size() != 1) {
			return false;
		}
		Column column = table.getColumns().get(Schema.key(table.getPrimaryKey().get(0)));
		ColumnType type = column == null ? null : column.getType();
		return type == null || type == ColumnType.INTEGER || type == ColumnType.SMALL_INTEGER || type == ColumnType.BIG_INTEGER || type == ColumnType.BIG_DECIMAL || type == ColumnType.DOUBLE
				|| type == ColumnType.FLOAT;
	}

	/**
	 * Returns the name of the sequence that PostgreSQL's plugin draws a table's
	 * primary keys from.
	 */
	private static String sequence(String table) {
		return table + "_seq";
	}

	/**
	 * Returns the name that PostgreSQL's plugin gives a table's primary key
	 * constraint, which is the table's, without its schema, and {@code _pk}.
	 */
	private static String constraint(String table) {
		return table.substring(table.lastIndexOf('.') + 1) + "_pk";
	}

	/**
	 * Returns the name that PostgreSQL's plugin gives the constraint of a
	 * foreign key from a table's columns: the table's, without its schema, and
	 * those of the first column at each end, which name the relationship that
	 * {@code addForeignKey} builds, each followed by an underscore, and
	 * {@code fk}.
	 */
	private static String foreignKeyConstraint(String table, List<String> sourceColumns, List<String> destinationColumns) {
		return unqualified(table) + "_" + sourceColumns.get(0) + "_" + destinationColumns.get(0) + "_fk";
	}

	/**
	 * Returns the name that PostgreSQL's plugin gives the index of a foreign
	 * key from a table's columns: the table's, without its schema, the
	 * columns' and {@code _idx}, each after an underscore.
	 */
	private static String index(String table, List<String> columns) {
		return table.substring(table.lastIndexOf('.') + 1) + "_" + String.join("_", columns) + "_idx";
	}

	/**
	 * Returns a variable for a table that has no entity to name it after, from
	 * its name: {@code auditLogTable} for {@code audit_log}.
	 */
	private static String variableFor(String table) {
		StringBuilder variable = new StringBuilder();
		boolean capital = false;
		for (char c : (table.equals(table.toUpperCase(Locale.ROOT)) ? table.toLowerCase(Locale.ROOT) : table).toCharArray()) {
			if (!Character.isJavaIdentifierPart(c) || c == '_' || c == '$') {
				capital = variable.length() > 0;
			} else if (variable.length() == 0) {
				variable.append(Character.isJavaIdentifierStart(c) ? String.valueOf(Character.toLowerCase(c)) : "table" + c);
			} else {
				variable.append(capital ? Character.toUpperCase(c) : c);
				capital = false;
			}
		}
		return variable.append(variable.length() == 0 ? "dropped" : "").append("Table").toString();
	}

	/**
	 * Returns the call that makes a column, without the table.
	 */
	private String call(Column column, boolean allowsNull, String defaultValue) {
		ColumnType type = column.getType();
		String nullRule = allowsNull ? "ALLOWS_NULL" : "NOT_NULL";
		String name = literal(column.getName());
		if ((type == ColumnType.INTEGER || type == ColumnType.BIG_INTEGER) && column.getPrecision() > 0) {
			imports.add("java.sql.Types");
			return "newColumn(" + name + ", Types." + type.getJdbcType() + ", 0, " + column.getPrecision() + ", 0, " + nullRule + ", null" + (defaultValue == null ? "" : ", " + defaultValue) + ")";
		}
		String method = type == ColumnType.LARGE_STRING && defaultValue != null ? "newStringColumn" : type.getMethod();
		StringBuilder call = new StringBuilder(method).append('(').append(name);
		switch (type.getArguments()) {
		case WIDTH:
			call.append(", ").append(column.getWidth());
			break;
		case PRECISION_SCALE:
			call.append(", ").append(column.getPrecision()).append(", ").append(column.getScale());
			break;
		default:
			break;
		}
		call.append(", ").append(nullRule);
		if (defaultValue != null) {
			call.append(", ").append(defaultValue);
		}
		return call.append(')').toString();
	}

	/**
	 * Returns a column's call, with its arguments, for a gap, or for a column
	 * with no call, its attribute's class and external type.
	 */
	private static String describe(Column column) {
		ColumnType type = column.getType();
		if (type == null) {
			String externalType = column.getExternalType() == null || column.getExternalType().trim().isEmpty() ? "" : " with external type " + column.getExternalType().trim();
			return "a column for " + column.getClassName() + externalType;
		}
		switch (type.getArguments()) {
		case WIDTH:
			return type.getMethod() + "(" + column.getWidth() + ")";
		case PRECISION_SCALE:
			return type.getMethod() + "(" + column.getPrecision() + ", " + column.getScale() + ")";
		default:
			return type.getMethod() + (column.getPrecision() > 0 ? "(" + column.getPrecision() + ")" : "");
		}
	}

	private static String firstEntity(Table table, Table otherwise) {
		if (!table.getEntities().isEmpty()) {
			return table.getEntities().get(0);
		}
		return otherwise.getEntities().isEmpty() ? null : otherwise.getEntities().get(0);
	}

	/**
	 * Returns a column's attribute, with its class and external type, for a
	 * gap.
	 */
	private static String describeAttribute(Column column) {
		String externalType = column.getExternalType() == null || column.getExternalType().trim().isEmpty() ? "" : " and external type " + column.getExternalType();
		return column.getAttribute() + ", whose class is " + column.getClassName() + externalType;
	}

	private static String describe(String table, List<String> columns) {
		return table + "(" + String.join(", ", columns) + ")";
	}

	/**
	 * Returns a unique variable for a table.
	 */
	private String variable(String key, String name) {
		String variable = declared.get(key);
		if (variable != null) {
			return variable;
		}
		variable = name;
		for (int i = 2; variables.contains(variable); i++) {
			variable = name + i;
		}
		return variable;
	}

	private void declare(String key, String variable, String table) {
		imports.add("er.extensions.migration.ERXMigrationTable");
		declared.put(key, variable);
		variables.add(variable);
		statement("ERXMigrationTable " + variable + " = " + table + ";");
	}

	private void change(String change) {
		changes.add(change);
	}

	private void statement(String statement) {
		lines.add(INDENT + statement);
	}

	/**
	 * Writes a gap: a comment that says what is left to decide, and what to do,
	 * and a line that doesn't compile.
	 */
	private void gap(String table, String object, String message, String instruction) {
		comment(message + " " + instruction);
		gaps.add(new Gap(table, entity, object, message));
		statement(GAP + ";");
	}

	/**
	 * Writes a {@code // TODO eogen:} comment, wrapped as
	 * {@link #commentLines(String)} wraps it.
	 */
	private void comment(String text) {
		for (String line : commentLines(text)) {
			statement(line);
		}
	}

	/**
	 * Returns the lines of a {@code // TODO eogen:} comment, without their
	 * indentation, wrapped, but not inside parentheses, so that a call it
	 * suggests stays on one line.
	 *
	 * @param text what it says
	 * @return lines
	 */
	static List<String> commentLines(String text) {
		List<String> lines = new ArrayList<>();
		List<String> words = new ArrayList<>();
		StringBuilder word = new StringBuilder();
		int depth = 0;
		for (String part : text.split(" ")) {
			if (word.length() > 0) {
				word.append(' ');
			}
			word.append(part);
			for (char c : part.toCharArray()) {
				depth += c == '(' ? 1 : c == ')' ? -1 : 0;
			}
			if (depth <= 0) {
				words.add(word.toString());
				word.setLength(0);
				depth = 0;
			}
		}
		if (word.length() > 0) {
			words.add(word.toString());
		}
		StringBuilder line = new StringBuilder("// TODO eogen:");
		boolean empty = true;
		for (String next : words) {
			if (!empty && line.length() + 1 + next.length() > COMMENT_WIDTH - 8) {
				lines.add(line.toString());
				line = new StringBuilder("//");
			}
			line.append(' ').append(next);
			empty = false;
		}
		lines.add(line.toString());
		return lines;
	}

	/**
	 * Returns a Java string literal.
	 *
	 * @param value a string
	 * @return the literal, in quotes
	 */
	static String literal(String value) {
		StringBuilder literal = new StringBuilder("\"");
		for (char c : value.toCharArray()) {
			switch (c) {
			case '"':
				literal.append("\\\"");
				break;
			case '\\':
				literal.append("\\\\");
				break;
			case '\n':
				literal.append("\\n");
				break;
			case '\r':
				literal.append("\\r");
				break;
			case '\t':
				literal.append("\\t");
				break;
			default:
				if (c < 0x20) {
					literal.append(String.format("\\u%04x", (int) c));
				} else {
					literal.append(c);
				}
			}
		}
		return literal.append('"').toString();
	}
}
