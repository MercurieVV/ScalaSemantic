Same context. The project uses cats, cats-effect, fs2, circe, tapir, refined, Scala 3.
List code that hand-rolls something these provide (JSON building, error handling via exceptions,
mutable state instead of Ref, manual folds instead of traverse/foldMap, ad-hoc typeclasses,
string-typed enums instead of enum/opaque types). Score 1-5 (5 = none).
JSON: {"score":n,"findings":[{"lines":"a-b","custom":"..","replaceWith":".."}]}
