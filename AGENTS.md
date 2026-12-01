## Instructions

Before saying that you are done, run the unit tests with `lein test` and fix any issues that arise.

Malli schema types should start with an upper case letter, and all functions should have a malli validator.

All def's and defn's should have comments explaining what they do.

Don't worry about backwards compatibility. There are no users. Just write the code in the cleanest way that makes the most sense.

Make sure that your Clojure is idiomatic and composable in pipes so that
its nice for a user to use from the REPL.

Never re-declare variables from other packages. Just import them and use them.

## Layout

Files meant to be used interactively in Clojure from a REPL go into ./src/clai/shell
