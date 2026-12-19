package net.logicsquad.eogen;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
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
 * names, the table of each index and constraint, its foreign keys, each with
 * its constraint's name on its table, its columns and what they reference, and
 * the sequence that each column's default draws from, for a migration to run
 * on, and that fails as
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
 * Or, {@link #renamingAsDerbyDoes() if asked}, as Derby does: no table that a
 * foreign key references is renamed, its own included, and no constraint is.
 * </p>
 * <p>
 * It knows the statements that the stubs of Wonder's API run to create, rename
 * and drop a table and its primary key support, and to add a foreign key, and
 * those that a migration runs to rename a constraint and an index, and to drop
 * a constraint, and no others. Its metadata gives its foreign keys.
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
	 * What a foreign key is: its columns, the table that it references, that
	 * table's columns, and the rest, such as its rules.
	 */
	private static final Pattern FOREIGN_KEY = Pattern.compile("\\(([^)]*)\\)\\s*REFERENCES\\s+([^\\s(]+)\\s*\\(([^)]*)\\)\\s*(.*)", Pattern.CASE_INSENSITIVE);

	/**
	 * The rules of a foreign key, in the order of the metadata's
	 * {@code importedKeyCascade} and the rest.
	 */
	private static final List<String> RULES = Collections.unmodifiableList(Arrays.asList("CASCADE", "RESTRICT", "SET NULL", "NO ACTION", "SET DEFAULT"));

	/**
	 * A savepoint, with the tables, sequences and defaults as they were at it.
	 */
	private static final class Saved implements Savepoint {
		private final Set<String> tables;

		private final Set<String> sequences;

		private final Map<String, String> defaults;

		private final Map<String, String> constraints;

		private final Map<String, String> indexes;

		private final Map<String, String> foreignKeys;

		private final int transaction;

		Saved(FakeDatabase database) {
			this.tables = new TreeSet<>(database.tables);
			this.sequences = new TreeSet<>(database.sequences);
			this.defaults = new TreeMap<>(database.defaults);
			this.constraints = new TreeMap<>(database.constraints);
			this.indexes = new TreeMap<>(database.indexes);
			this.foreignKeys = new TreeMap<>(database.foreignKeys);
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
	 * What each foreign key is, as {@link #FOREIGN_KEY} has it, or empty if
	 * the test doesn't say, by its constraint: its table, a space and its name.
	 */
	private final Map<String, String> foreignKeys = new TreeMap<>();

	private final List<String> statements = new ArrayList<>();

	private boolean aborted;

	private boolean endsWithEachStatement;

	private boolean takesTheSchemaInARename;

	private boolean needsConstraintNamesUniqueInTheSchema;

	private boolean renamesAsDerbyDoes;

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
		return foreignKey(name, table, "");
	}

	/**
	 * Gives a table a foreign key, as if an earlier migration had.
	 *
	 * @param foreignKey what it is, as a statement that adds it has it after
	 *        {@code FOREIGN KEY}: {@code (tag_id) REFERENCES tag (id)}
	 */
	FakeDatabase foreignKey(String name, String table, String foreignKey) {
		foreignKeys.put(table + " " + name, foreignKey);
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
	 * Makes it refuse to rename a table that a foreign key references, and have
	 * no statement to rename a constraint, as Derby does.
	 */
	FakeDatabase renamingAsDerbyDoes() {
		renamesAsDerbyDoes = true;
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
		return foreignKeys.keySet();
	}

	/**
	 * Returns what each foreign key is, as a statement that adds it has it
	 * after {@code FOREIGN KEY}, or empty if the test didn't say, by its
	 * constraint, as {@link #getForeignKeys()} has it.
	 */
	Map<String, String> getReferences() {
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
				switch (metaDataMethod.getName()) {
				case "supportsSavepoints":
					return true;
				case "dataDefinitionCausesTransactionCommit":
					return endsWithEachStatement;
				case "storesUpperCaseIdentifiers":
				case "storesLowerCaseIdentifiers":
					return false;
				case "getIdentifierQuoteString":
					return "\"";
				case "getExportedKeys":
				case "getImportedKeys":
					return foreignKeys((String) metaDataArguments[1], (String) metaDataArguments[2], metaDataMethod.getName().equals("getExportedKeys"));
				default:
					throw new UnsupportedOperationException(metaDataMethod.toString());
				}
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
			foreignKeys.putAll(saved.foreignKeys);
			aborted = false;
			return null;
		default:
			throw new UnsupportedOperationException(method.toString());
		}
	}

	/**
	 * Returns a row for each column of the foreign keys that reference a table,
	 * or that it has: the table in a schema, or, if that is {@code null}, every
	 * table of the name.
	 */
	private ResultSet foreignKeys(String schema, String table, boolean exported) {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (Map.Entry<String, String> entry : foreignKeys.entrySet()) {
			int space = entry.getKey().indexOf(' ');
			String source = entry.getKey().substring(0, space);
			Matcher matcher = FOREIGN_KEY.matcher(entry.getValue());
			if (!matcher.matches()) {
				continue;
			}
			String own = exported ? matcher.group(2) : source;
			if (!own.equals(schema + "." + table) && !(schema == null && own.equals(schema(own) + table))) {
				continue;
			}
			String[] columns = matcher.group(1).split("\\s*,\\s*");
			String[] destinationColumns = matcher.group(3).split("\\s*,\\s*");
			for (int i = 0; i < columns.length; i++) {
				Map<String, Object> row = new HashMap<>();
				putTable(row, "FKTABLE", source);
				putTable(row, "PKTABLE", matcher.group(2));
				row.put("FKCOLUMN_NAME", columns[i]);
				row.put("PKCOLUMN_NAME", destinationColumns[i]);
				row.put("FK_NAME", entry.getKey().substring(space + 1));
				row.put("DELETE_RULE", rule("DELETE", matcher.group(4)));
				row.put("UPDATE_RULE", rule("UPDATE", matcher.group(4)));
				row.put("DEFERRABILITY", matcher.group(4).contains("DEFERRABLE") ? DatabaseMetaData.importedKeyInitiallyDeferred : DatabaseMetaData.importedKeyNotDeferrable);
				rows.add(row);
			}
		}
		Iterator<Map<String, Object>> iterator = rows.iterator();
		Map<String, Object> current = new HashMap<>();
		return proxy(ResultSet.class, (method, arguments) -> {
			switch (method.getName()) {
			case "next":
				current.clear();
				if (iterator.hasNext()) {
					current.putAll(iterator.next());
				}
				return !current.isEmpty();
			case "getString":
			case "getInt":
				if (!current.containsKey(arguments[0])) {
					throw new SQLException("Column '" + arguments[0] + "' not found.", "S0022");
				}
				return current.get(arguments[0]);
			case "close":
				return null;
			default:
				throw new UnsupportedOperationException(method.toString());
			}
		});
	}

	private static void putTable(Map<String, Object> row, String prefix, String table) {
		row.put(prefix + "_SCHEM", schema(table).isEmpty() ? null : table.substring(0, table.lastIndexOf('.')));
		row.put(prefix + "_NAME", table.substring(table.lastIndexOf('.') + 1));
	}

	/**
	 * Returns the metadata's number for a foreign key's rule, from what
	 * follows what it references.
	 */
	private static int rule(String kind, String rules) {
		for (String rule : RULES) {
			if (rules.contains("ON " + kind + " " + rule)) {
				return RULES.indexOf(rule);
			}
		}
		return DatabaseMetaData.importedKeyNoAction;
	}

	private int execute(String statement) throws SQLException {
		if (aborted) {
			throw aborted();
		}
		// It folds no names, so a quoted name is the same as one that isn't.
		String sql = statement.replace("\"", "");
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
				foreignKeys.keySet().removeIf(foreignKey -> foreignKey.startsWith(name + " "));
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
		statements.add(statement);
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
	 * defaults of its columns, its constraints and its indexes with it, and
	 * which the foreign keys that reference it follow, the rename or the drop
	 * of one of its constraints, the default of a column, a foreign key, which
	 * needs the table it references, another named constraint, or another
	 * change, such as an unnamed primary key, that only needs the table.
	 */
	private void alter(String sql, String[] words, String name) throws SQLException {
		exists(tables, name);
		if (words.length == 6 && words[3].equalsIgnoreCase("RENAME") && words[4].equalsIgnoreCase("TO")) {
			String newName = takesTheSchemaInARename ? words[5] : schema(name) + unqualified(words[5]);
			for (Map.Entry<String, String> foreignKey : foreignKeys.entrySet()) {
				Matcher matcher = FOREIGN_KEY.matcher(foreignKey.getValue());
				if (matcher.matches() && matcher.group(2).equals(name)) {
					if (renamesAsDerbyDoes) {
						throw new SQLException("Operation 'RENAME' cannot be performed on object '" + name + "' because CONSTRAINT '" + foreignKey.getKey() + "' is dependent on that object.", "X0Y25");
					}
					foreignKey.setValue(foreignKey.getValue().substring(0, matcher.start(2)) + newName + foreignKey.getValue().substring(matcher.end(2)));
				}
			}
			create(tables, newName);
			tables.remove(name);
			for (String column : new ArrayList<>(defaults.keySet())) {
				if (column.startsWith(name + ".")) {
					defaults.put(newName + column.substring(name.length()), defaults.remove(column));
				}
			}
			constraints.replaceAll((constraint, table) -> table.equals(name) ? newName : table);
			indexes.replaceAll((index, table) -> table.equals(name) ? newName : table);
			for (String foreignKey : new ArrayList<>(foreignKeys.keySet())) {
				if (foreignKey.startsWith(name + " ")) {
					foreignKeys.put(newName + foreignKey.substring(name.length()), foreignKeys.remove(foreignKey));
				}
			}
			return;
		}
		if (words.length == 8 && words[3].equalsIgnoreCase("RENAME") && words[4].equalsIgnoreCase("CONSTRAINT") && words[6].equalsIgnoreCase("TO")) {
			if (renamesAsDerbyDoes) {
				throw new SQLException("Syntax error: Encountered \"RENAME\" at line 1, column " + (sql.indexOf("RENAME") + 1) + ".", "42X01");
			}
			if (foreignKeys.containsKey(name + " " + words[5])) {
				String newForeignKey = name + " " + unqualified(words[7]);
				foreignKeyUnused(newForeignKey);
				foreignKeys.put(newForeignKey, foreignKeys.remove(name + " " + words[5]));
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
		if (words.length == 6 && words[3].equalsIgnoreCase("DROP") && words[4].equalsIgnoreCase("CONSTRAINT")) {
			if (foreignKeys.remove(name + " " + words[5]) == null && !constraints.remove(schema(name) + words[5], name)) {
				throw new SQLException("ERROR: constraint \"" + words[5] + "\" of relation \"" + name + "\" does not exist", "42704");
			}
			return;
		}
		if (words.length > 6 && words[3].equalsIgnoreCase("ADD") && words[4].equalsIgnoreCase("CONSTRAINT") && words[6].equalsIgnoreCase("FOREIGN")) {
			Matcher matcher = FOREIGN_KEY.matcher(sql);
			if (!matcher.find()) {
				throw new SQLException("ERROR: syntax error at end of input", "42601");
			}
			exists(tables, matcher.group(2));
			String foreignKey = name + " " + unqualified(words[5]);
			foreignKeyUnused(foreignKey);
			foreignKeys.put(foreignKey, matcher.group());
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
			if (foreignKeys.containsKey(foreignKey)) {
				throw new SQLException("ERROR: constraint \"" + name + "\" for relation \"" + table + "\" already exists", "42710");
			}
			return;
		}
		for (String other : foreignKeys.keySet()) {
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
