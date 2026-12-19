package net.logicsquad.eogen;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A database that keeps only the names of its tables, sequences, indexes and
 * named constraints with an index, as a primary key's has, which share their
 * names, the table of each index and constraint, the names of its foreign
 * keys' constraints, each on its table, and the sequence that each column's
 * default draws from, for a migration to run on, and that fails as
 * PostgreSQL does: a statement that creates what exists, or drops, alters or
 * uses what doesn't, fails, and then so does every statement of the
 * transaction, until it rolls back to a savepoint set before the one that
 * failed. As on PostgreSQL, a table's rename leaves its sequence's, its
 * constraints' and its indexes' names as they are, until a constraint or an
 * index is renamed, a table's drop takes its indexes and constraints, and a
 * sequence's drop, with {@code CASCADE}, takes the defaults that draw from
 * it. A foreign key's constraint has a name that needs to be unique only on
 * its table, as on PostgreSQL, or,
 * {@link #needingConstraintNamesUniqueInTheSchema() if asked}, in its
 * table's schema, as on H2, and goes with its table.
 * <p>
 * A name is in the schema that it is qualified with, and an index's and a
 * named constraint's are in their table's, as on PostgreSQL. A rename takes
 * a name without a schema, and keeps it in its own, as PostgreSQL's does, or,
 * {@link #takingTheSchemaInARename() if asked}, a name with one, as MySQL's
 * does, which puts a name without one in the default schema.
 * </p>
 * <p>
 * Or, {@link #endingTheTransactionWithEachStatement() if asked}, as H2 does:
 * each statement ends the transaction, whether or not it fails, so that none
 * fails for an earlier one, but a savepoint set before it is no longer valid.
 * </p>
 * <p>
 * It knows the statements that the stubs of Wonder's API run to create, rename
 * and drop a table and its primary key support, and to add a foreign key, and
 * those that a migration runs to rename a constraint and an index, and no
 * others.
 * </p>
 */
final class FakeDatabase {
	/**
	 * The statement of PostgreSQL's plugin that sets a sequence to the largest
	 * key: the sequence, the column and the table.
	 */
	private static final Pattern SETVAL = Pattern.compile("CREATE TEMP TABLE \\S+ AS SELECT SETVAL\\('([^']+)', \\(SELECT MAX\\(([^)]+)\\) FROM ([^)]+)\\)\\)", Pattern.CASE_INSENSITIVE);

	/**
	 * The statement of PostgreSQL's plugin that gives a key its default: the
	 * column and the sequence.
	 */
	private static final Pattern SET_DEFAULT = Pattern.compile("ALTER TABLE \\S+ ALTER COLUMN (\\S+) SET DEFAULT nextval\\( '([^']+)' \\)", Pattern.CASE_INSENSITIVE);

	/**
	 * The statement of PostgreSQL's plugin that makes the index of a foreign
	 * key: the index and the table.
	 */
	private static final Pattern CREATE_INDEX = Pattern.compile("CREATE INDEX (\\S+) ON ([^\\s(]+)\\s*\\(.*\\)", Pattern.CASE_INSENSITIVE);

	/**
	 * The table that a foreign key's constraint references.
	 */
	private static final Pattern REFERENCES = Pattern.compile("\\sREFERENCES\\s+(\\S+)", Pattern.CASE_INSENSITIVE);

	/**
	 * A savepoint, with the tables, sequences and defaults as they were at it.
	 */
	private static final class Saved implements Savepoint {
		private final Set<String> tables;

		private final Set<String> sequences;

		private final Map<String, String> defaults;

		private final Map<String, String> constraints;

		private final Map<String, String> indexes;

		private final Set<String> foreignKeys;

		private final int transaction;

		Saved(FakeDatabase database) {
			this.tables = new TreeSet<>(database.tables);
			this.sequences = new TreeSet<>(database.sequences);
			this.defaults = new TreeMap<>(database.defaults);
			this.constraints = new TreeMap<>(database.constraints);
			this.indexes = new TreeMap<>(database.indexes);
			this.foreignKeys = new TreeSet<>(database.foreignKeys);
			this.transaction = database.transaction;
		}

		@Override
		public int getSavepointId() {
			return 0;
		}

		@Override
		public String getSavepointName() {
			return null;
		}
	}

	private final Set<String> tables = new TreeSet<>();

	private final Set<String> sequences = new TreeSet<>();

	/**
	 * The sequence that each column's default draws from, by
	 * {@code table.column}.
	 */
	private final Map<String, String> defaults = new TreeMap<>();

	/**
	 * The table of each named constraint, by its name.
	 */
	private final Map<String, String> constraints = new TreeMap<>();

	/**
	 * The table of each index, by its name.
	 */
	private final Map<String, String> indexes = new TreeMap<>();

	/**
	 * The constraint of each foreign key, as its table, a space and its name.
	 */
	private final Set<String> foreignKeys = new TreeSet<>();

	private final List<String> statements = new ArrayList<>();

	private boolean aborted;

	private boolean endsWithEachStatement;

	private boolean takesTheSchemaInARename;

	private boolean needsConstraintNamesUniqueInTheSchema;

	/**
	 * How many transactions have ended.
	 */
	private int transaction;

	private final Connection connection = proxy(Connection.class, this::connection);

	/**
	 * Adds a table, as if an earlier migration had created it.
	 */
	FakeDatabase table(String name) {
		tables.add(name);
		return this;
	}

	/**
	 * Adds a sequence, as if an earlier migration had created it.
	 */
	FakeDatabase sequence(String name) {
		sequences.add(name);
		return this;
	}

	/**
	 * Gives a table a named constraint, as if an earlier migration had.
	 */
	FakeDatabase constraint(String name, String table) {
		constraints.put(name, table);
		return this;
	}

	/**
	 * Gives a table an index, as if an earlier migration had.
	 */
	FakeDatabase index(String name, String table) {
		indexes.put(name, table);
		return this;
	}

	/**
	 * Gives a table a foreign key's constraint, as if an earlier migration
	 * had.
	 */
	FakeDatabase foreignKey(String name, String table) {
		foreignKeys.add(table + " " + name);
		return this;
	}

	/**
	 * Gives a column, as {@code table.column}, a default that draws from a
	 * sequence, as if an earlier migration had.
	 */
	FakeDatabase nextval(String column, String sequence) {
		defaults.put(column, sequence);
		return this;
	}

	/**
	 * Makes it fail as H2 does, and not as PostgreSQL does.
	 */
	FakeDatabase endingTheTransactionWithEachStatement() {
		endsWithEachStatement = true;
		return this;
	}

	/**
	 * Makes a table's rename take a name with a schema, as MySQL's does, and
	 * not as PostgreSQL's does.
	 */
	FakeDatabase takingTheSchemaInARename() {
		takesTheSchemaInARename = true;
		return this;
	}

	/**
	 * Makes a foreign key's constraint need a name that is unique in its
	 * table's schema, as H2's does, and not only on its table, as
	 * PostgreSQL's does.
	 */
	FakeDatabase needingConstraintNamesUniqueInTheSchema() {
		needsConstraintNamesUniqueInTheSchema = true;
		return this;
	}

	/**
	 * Returns a connection in a transaction, with auto-commit off.
	 */
	Connection getConnection() {
		return connection;
	}

	Set<String> getTables() {
		return tables;
	}

	Set<String> getSequences() {
		return sequences;
	}

	/**
	 * Returns the sequence that each column's default draws from, by
	 * {@code table.column}.
	 */
	Map<String, String> getDefaults() {
		return defaults;
	}

	/**
	 * Returns the table of each named constraint, by its name.
	 */
	Map<String, String> getConstraints() {
		return constraints;
	}

	/**
	 * Returns the table of each index, by its name.
	 */
	Map<String, String> getIndexes() {
		return indexes;
	}

	/**
	 * Returns the constraint of each foreign key, as its table, a space and
	 * its name.
	 */
	Set<String> getForeignKeys() {
		return foreignKeys;
	}

	/**
	 * Returns the statements that ran, without those that failed, since the
	 * last commit.
	 */
	List<String> getStatements() {
		return statements;
	}

	/**
	 * Ends the transaction as {@code ERXMigrator} ends a migration's: with an
	 * update of the model's version, which fails if a statement failed, and a
	 * commit.
	 */
	void commit() throws SQLException {
		execute("UPDATE _dbupdater SET version = version + 1");
		statements.clear();
	}

	private Object connection(Method method, Object[] arguments) throws SQLException {
		switch (method.getName()) {
		case "getAutoCommit":
			return false;
		case "getMetaData":
			return proxy(DatabaseMetaData.class, (metaDataMethod, metaDataArguments) -> {
				if (metaDataMethod.getName().equals("supportsSavepoints")) {
					return true;
				}
				throw new UnsupportedOperationException(metaDataMethod.toString());
			});
		case "createStatement":
			return proxy(Statement.class, (statementMethod, statementArguments) -> {
				switch (statementMethod.getName()) {
				case "executeUpdate":
					return execute((String) statementArguments[0]);
				case "close":
					return null;
				default:
					throw new UnsupportedOperationException(statementMethod.toString());
				}
			});
		case "setSavepoint":
			if (aborted) {
				throw aborted();
			}
			return new Saved(this);
		case "rollback":
			if (arguments == null) {
				throw new UnsupportedOperationException(method.toString());
			}
			Saved saved = (Saved) arguments[0];
			if (saved.transaction != transaction) {
				throw new SQLException("Savepoint is invalid", "90063");
			}
			tables.clear();
			tables.addAll(saved.tables);
			sequences.clear();
			sequences.addAll(saved.sequences);
			defaults.clear();
			defaults.putAll(saved.defaults);
			constraints.clear();
			constraints.putAll(saved.constraints);
			indexes.clear();
			indexes.putAll(saved.indexes);
			foreignKeys.clear();
			foreignKeys.addAll(saved.foreignKeys);
			aborted = false;
			return null;
		default:
			throw new UnsupportedOperationException(method.toString());
		}
	}

	private int execute(String sql) throws SQLException {
		if (aborted) {
			throw aborted();
		}
		String[] words = sql.trim().split("\\s+");
		String kind = words.length < 3 ? "" : (words[0] + " " + words[1]).toUpperCase(Locale.ROOT);
		String name = words.length < 3 ? "" : words[2];
		try {
			switch (kind) {
			case "CREATE TABLE":
				create(tables, name);
				break;
			case "CREATE TEMP":
				setval(sql, words[3]);
				break;
			case "DROP TABLE":
				drop(tables, name, "table");
				defaults.keySet().removeIf(column -> column.startsWith(name + "."));
				constraints.values().removeIf(name::equals);
				indexes.values().removeIf(name::equals);
				foreignKeys.removeIf(foreignKey -> foreignKey.startsWith(name + " "));
				break;
			case "CREATE SEQUENCE":
				create(sequences, name);
				break;
			case "DROP SEQUENCE":
				if (!sql.toUpperCase(Locale.ROOT).endsWith(" CASCADE") && defaults.containsValue(name)) {
					throw new SQLException("ERROR: cannot drop sequence " + name + " because other objects depend on it", "2BP01");
				}
				drop(sequences, name, "sequence");
				defaults.values().removeIf(name::equals);
				break;
			case "ALTER TABLE":
				alter(sql, words, name);
				break;
			case "CREATE INDEX":
				createIndex(sql);
				break;
			case "ALTER INDEX":
				if (words.length != 6 || !words[3].equalsIgnoreCase("RENAME") || !words[4].equalsIgnoreCase("TO")) {
					throw new SQLException("ERROR: syntax error at or near \"" + words[3] + "\"", "42601");
				}
				if (!indexes.containsKey(name)) {
					throw new SQLException("ERROR: relation \"" + name + "\" does not exist", "42P01");
				}
				String newIndex = schema(name) + unqualified(words[5]);
				unused(newIndex);
				indexes.put(newIndex, indexes.remove(name));
				break;
			case "UPDATE _DBUPDATER":
				break;
			default:
				throw new SQLException("ERROR: syntax error at or near \"" + words[0] + "\"", "42601");
			}
		} catch (SQLException e) {
			aborted = !endsWithEachStatement;
			throw e;
		} finally {
			if (endsWithEachStatement) {
				transaction++;
			}
		}
		statements.add(sql);
		return 0;
	}

	/**
	 * Runs the statement of PostgreSQL's plugin that sets a sequence to the
	 * largest key, which it makes a temporary table of.
	 */
	private void setval(String sql, String temporaryTable) throws SQLException {
		Matcher matcher = SETVAL.matcher(sql);
		if (!matcher.matches()) {
			throw new SQLException("ERROR: syntax error at or near \"TEMP\"", "42601");
		}
		exists(sequences, matcher.group(1));
		exists(tables, matcher.group(3));
		create(tables, temporaryTable);
	}

	/**
	 * Runs the statement of PostgreSQL's plugin that makes the index of a
	 * foreign key.
	 */
	private void createIndex(String sql) throws SQLException {
		Matcher matcher = CREATE_INDEX.matcher(sql);
		if (!matcher.matches()) {
			throw new SQLException("ERROR: syntax error at or near \"INDEX\"", "42601");
		}
		exists(tables, matcher.group(2));
		String index = schema(matcher.group(2)) + matcher.group(1);
		unused(index);
		indexes.put(index, matcher.group(2));
	}

	/**
	 * Runs a statement that alters a table: its rename, which takes the
	 * defaults of its columns, its constraints and its indexes with it, the
	 * rename of one of its constraints, the default of a column, a foreign key,
	 * which needs the table it references, another named constraint, or
	 * another change, such as an unnamed primary key, that only needs the
	 * table.
	 */
	private void alter(String sql, String[] words, String name) throws SQLException {
		exists(tables, name);
		if (words.length == 6 && words[3].equalsIgnoreCase("RENAME") && words[4].equalsIgnoreCase("TO")) {
			String newName = takesTheSchemaInARename ? words[5] : schema(name) + unqualified(words[5]);
			create(tables, newName);
			tables.remove(name);
			for (String column : new ArrayList<>(defaults.keySet())) {
				if (column.startsWith(name + ".")) {
					defaults.put(newName + column.substring(name.length()), defaults.remove(column));
				}
			}
			constraints.replaceAll((constraint, table) -> table.equals(name) ? newName : table);
			indexes.replaceAll((index, table) -> table.equals(name) ? newName : table);
			for (String foreignKey : new ArrayList<>(foreignKeys)) {
				if (foreignKey.startsWith(name + " ")) {
					foreignKeys.remove(foreignKey);
					foreignKeys.add(newName + foreignKey.substring(name.length()));
				}
			}
			return;
		}
		if (words.length == 8 && words[3].equalsIgnoreCase("RENAME") && words[4].equalsIgnoreCase("CONSTRAINT") && words[6].equalsIgnoreCase("TO")) {
			if (foreignKeys.contains(name + " " + words[5])) {
				String newForeignKey = name + " " + unqualified(words[7]);
				foreignKeyUnused(newForeignKey);
				foreignKeys.remove(name + " " + words[5]);
				foreignKeys.add(newForeignKey);
				return;
			}
			if (!name.equals(constraints.get(schema(name) + words[5]))) {
				throw new SQLException("ERROR: constraint \"" + words[5] + "\" for table \"" + name + "\" does not exist", "42704");
			}
			String newConstraint = schema(name) + unqualified(words[7]);
			unused(newConstraint);
			constraints.put(newConstraint, constraints.remove(schema(name) + words[5]));
			return;
		}
		if (words.length > 6 && words[3].equalsIgnoreCase("ADD") && words[4].equalsIgnoreCase("CONSTRAINT") && words[6].equalsIgnoreCase("FOREIGN")) {
			Matcher references = REFERENCES.matcher(sql);
			if (!references.find()) {
				throw new SQLException("ERROR: syntax error at end of input", "42601");
			}
			exists(tables, references.group(1));
			String foreignKey = name + " " + unqualified(words[5]);
			foreignKeyUnused(foreignKey);
			foreignKeys.add(foreignKey);
			return;
		}
		if (words.length > 5 && words[3].equalsIgnoreCase("ADD") && words[4].equalsIgnoreCase("CONSTRAINT")) {
			String constraint = schema(name) + unqualified(words[5]);
			unused(constraint);
			constraints.put(constraint, name);
			return;
		}
		Matcher matcher = SET_DEFAULT.matcher(sql);
		if (matcher.matches()) {
			exists(sequences, matcher.group(2));
			defaults.put(name + "." + matcher.group(1), matcher.group(2));
		}
	}

	/**
	 * Fails if a table, a sequence, an index or a named constraint with an
	 * index has a name already, as PostgreSQL does, whose indexes share their
	 * names with tables and sequences.
	 */
	private void unused(String name) throws SQLException {
		if (tables.contains(name) || sequences.contains(name) || constraints.containsKey(name) || indexes.containsKey(name)) {
			throw new SQLException("ERROR: relation \"" + name + "\" already exists", "42P07");
		}
	}

	/**
	 * Fails if a foreign key's constraint of a name is there already, given as
	 * the table, a space and the name: on the table, as PostgreSQL does, or,
	 * if asked, in the table's schema, as H2 does.
	 */
	private void foreignKeyUnused(String foreignKey) throws SQLException {
		int space = foreignKey.indexOf(' ');
		String table = foreignKey.substring(0, space);
		String name = foreignKey.substring(space + 1);
		if (!needsConstraintNamesUniqueInTheSchema) {
			if (foreignKeys.contains(foreignKey)) {
				throw new SQLException("ERROR: constraint \"" + name + "\" for relation \"" + table + "\" already exists", "42710");
			}
			return;
		}
		for (String other : foreignKeys) {
			int otherSpace = other.indexOf(' ');
			if (other.substring(otherSpace + 1).equals(name) && schema(other.substring(0, otherSpace)).equals(schema(table))) {
				throw new SQLException("Constraint \"" + name.toUpperCase(Locale.ROOT) + "\" already exists", "90045");
			}
		}
	}

	/**
	 * Returns the schema of a name, with a full stop, or empty.
	 */
	private static String schema(String name) {
		return name.substring(0, name.lastIndexOf('.') + 1);
	}

	/**
	 * Returns a name that a statement creates or renames something to, which
	 * takes no schema, as on PostgreSQL.
	 */
	private static String unqualified(String name) throws SQLException {
		if (name.contains(".")) {
			throw new SQLException("ERROR: syntax error at or near \".\"", "42601");
		}
		return name;
	}

	private static void exists(Set<String> names, String name) throws SQLException {
		if (!names.contains(name)) {
			throw new SQLException("ERROR: relation \"" + name + "\" does not exist", "42P01");
		}
	}

	private void create(Set<String> names, String name) throws SQLException {
		unused(name);
		names.add(name);
	}

	private static void drop(Set<String> names, String name, String kind) throws SQLException {
		if (!names.remove(name)) {
			throw new SQLException("ERROR: " + kind + " \"" + name + "\" does not exist", "42P01");
		}
	}

	private static SQLException aborted() {
		return new SQLException("ERROR: current transaction is aborted, commands ignored until end of transaction block", "25P02");
	}

	/**
	 * What a connection, a statement or the connection's metadata does for
	 * a method.
	 */
	private interface Behaviour {
		Object invoke(Method method, Object[] arguments) throws SQLException;
	}

	private static <T> T proxy(Class<T> type, Behaviour behaviour) {
		InvocationHandler handler = (proxy, method, arguments) -> {
			if (method.getDeclaringClass() == Object.class) {
				try {
					return method.invoke(behaviour, arguments);
				} catch (InvocationTargetException e) {
					throw e.getCause();
				}
			}
			return behaviour.invoke(method, arguments);
		};
		return type.cast(Proxy.newProxyInstance(FakeDatabase.class.getClassLoader(), new Class<?>[] { type }, handler));
	}
}
