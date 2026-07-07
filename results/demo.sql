-- CS122 NanoDB feature demonstration
CREATE TABLE employees (emp_id INTEGER, name VARCHAR(20), dept VARCHAR(10), salary INTEGER);
INSERT INTO employees VALUES (1, 'Alice',   'Eng',   120000);
INSERT INTO employees VALUES (2, 'Bob',     'Eng',    95000);
INSERT INTO employees VALUES (3, 'Carol',   'Sales', 105000);
INSERT INTO employees VALUES (4, 'Dan',     'Sales',  85000);
INSERT INTO employees VALUES (5, 'Eve',     'Eng',   130000);

CREATE TABLE depts (dept VARCHAR(10), location VARCHAR(15));
INSERT INTO depts VALUES ('Eng',   'Building A');
INSERT INTO depts VALUES ('Sales', 'Building B');

-- Assignment 1: UPDATE and DELETE (variable-size column resize + NULL handling)
UPDATE employees SET name = 'Alexandra' WHERE emp_id = 1;
UPDATE employees SET dept = NULL WHERE emp_id = 4;
DELETE FROM employees WHERE emp_id = 2;
SELECT emp_id, name, dept, salary FROM employees;

-- Assignment 2: grouping + aggregation
SELECT dept, COUNT(*), AVG(salary), MAX(salary) FROM employees GROUP BY dept;

-- Assignment 2: inner join
SELECT e.name, e.salary, d.location
FROM employees e JOIN depts d ON e.dept = d.dept;

-- Assignment 2: left-outer join (Dan has NULL dept -> unmatched)
SELECT e.name, d.location
FROM employees e LEFT JOIN depts d ON e.dept = d.dept;

-- Assignment 3: statistics collection and plan costing
ANALYZE employees, depts;
EXPLAIN SELECT * FROM employees WHERE salary > 100000;

-- Assignment 5: subqueries
SELECT name FROM employees WHERE salary > (SELECT AVG(salary) FROM employees);
SELECT name FROM employees WHERE dept IN (SELECT dept FROM depts WHERE location = 'Building A');
