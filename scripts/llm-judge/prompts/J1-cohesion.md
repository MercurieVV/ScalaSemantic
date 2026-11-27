You are reviewing one Scala 3 source file from an MCP server that analyses SemanticDB.
Module purposes: core=index loading/lookup; pc=presentation compiler; domain=models;
analysis=query engine; wire=JSON codecs+schemas; mcp=JSON-RPC protocol+tool registry; launcher=install CLI.
File: <path>  Module: <module>
<source>

Score 1-5: does this file have ONE reason to change, and does it belong in its module?
5 = one concern, fits module purpose. 3 = 2-3 concerns or one misplaced concern. 1 = grab-bag.
Return JSON: {"score":n,"concerns":[{"name":..,"lines":"a-b","belongsIn":"<module>"}],"evidence":"..."}
