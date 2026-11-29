You get all main sources of module <module> plus the public signatures of its dependencies.
Find places where the SAME concept is implemented more than once in different ways
(not textual clones — e.g. two location formatters, two ways to resolve a symbol by name,
two error-to-JSON paths). Score 1-5 (5 = each concept has one implementation).
JSON: {"score":n,"duplicates":[{"concept":"..","sites":["path:line",..],"keep":"path:line"}]}
