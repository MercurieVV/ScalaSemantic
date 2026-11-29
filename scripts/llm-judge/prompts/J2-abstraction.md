Same context. Within each function, are all statements at the same level of abstraction
(business intent vs. JSON/string/IO plumbing)? Flag functions mixing levels.
Score 1-5 (5 = every function reads at one level). JSON:
{"score":n,"mixedFunctions":[{"name":..,"lines":"a-b","levels":["..",".."]}],"evidence":".."}
