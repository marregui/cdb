-- The tables and the queries of docs/cdb-sql.md that PostgreSQL runs too: a statement ends with a semicolon at the
-- end of its line. {double} and the like stand for the name each database has for the type (statements.py).
CREATE TABLE weather (
    ts {time},
    city {symbol},
    temp {double},
    rain {long},
    sunny {bool},
    note {text}
){partitions};
INSERT INTO weather (ts, city, temp, rain, sunny, note) VALUES
    ('2026-06-01T06:00:00Z', 'Madrid', 18.0, 0, true, 'clear'),
    ('2026-06-01T06:00:00Z', 'Oslo', 9.5, 2, false, 'drizzle'),
    ('2026-06-01T12:00:00Z', 'Madrid', 29.5, 0, true, 'hot'),
    ('2026-06-01T12:00:00Z', 'Oslo', 14.0, 5, false, 'rain'),
    ('2026-06-01T12:30:00Z', 'Lima', 19.0, 0, false, 'fog'),
    ('2026-06-01T18:00:00Z', 'Madrid', 27.0, 0, true, NULL),
    ('2026-06-01T18:00:00Z', 'Oslo', 12.5, 1, false, 'drizzle'),
    ('2026-06-02T06:00:00Z', 'Madrid', 19.5, 0, true, 'clear'),
    ('2026-06-02T06:00:00Z', 'Oslo', 8.0, 0, true, 'clear'),
    ('2026-06-02T12:00:00Z', 'Madrid', 31.0, 0, true, 'hot'),
    ('2026-06-02T12:00:00Z', 'Oslo', NULL, 3, false, 'sensor fault'),
    ('2026-06-02T12:00:00Z', 'Lima', 18.5, 0, false, 'fog');
CREATE TABLE cities (city {symbol}, country {text}, population {long});
INSERT INTO cities VALUES
    ('Madrid', 'Spain', 3300000), ('Oslo', 'Norway', 700000), ('Tokyo', 'Japan', 14000000);
CREATE TABLE pumps (pump {symbol}, alarm {bool});
INSERT INTO pumps VALUES ('p1', true), ('p2', false), ('p3', NULL);
SELECT city, avg(temp) AS avg_temp
FROM weather
WHERE temp > 10
GROUP BY city
ORDER BY avg_temp DESC
LIMIT 2;
SELECT ts, city, temp FROM weather;
SELECT city, temp, temp * 9 / 5 + 32 AS fahrenheit FROM weather ORDER BY ts, city LIMIT 3;
SELECT ts, city, temp FROM weather WHERE temp > 25 ORDER BY ts;
SELECT pump, alarm, NOT alarm AS negated, alarm != true AS differs FROM pumps;
SELECT ts, city, temp FROM weather ORDER BY city, temp DESC LIMIT 4;
SELECT count(*), count(temp), avg(temp), min(temp), max(temp), sum(rain) FROM weather;
SELECT city, count(*) AS readings, avg(temp) AS avg_temp, sum(rain) AS rain
FROM weather
GROUP BY city ORDER BY city;
SELECT city, avg(temp) AS avg_temp FROM weather
GROUP BY city HAVING avg(temp) > 15 ORDER BY city;
WITH daily AS (
    SELECT city, max(temp) AS hottest FROM weather GROUP BY city
)
SELECT * FROM daily WHERE hottest > 15 ORDER BY hottest;
SELECT ts, city, temp FROM weather
WHERE city IN (SELECT city FROM cities WHERE population > 1000000);
SELECT ts, city, temp,
       temp - lag(temp) OVER (PARTITION BY city ORDER BY ts) AS change
FROM weather WHERE city = 'Madrid' ORDER BY ts;
SELECT * FROM (
    SELECT city, ts, temp,
           row_number() OVER (PARTITION BY city ORDER BY temp DESC) AS place
    FROM weather WHERE temp IS NOT NULL
) WHERE place = 1 ORDER BY city;
