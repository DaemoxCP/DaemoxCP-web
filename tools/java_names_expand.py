"""From the decisions on a slice of Java names (r26) to the two maps of tools/JavaRename.java.

The names are chosen once per name, by meaning, and this expands them into one selector per declaration: the types
for the first pass, then the members, variables and enum constants for the second, with the owners already under
their new type names (the second pass runs on the tree the first one left).

The decisions file, one per line ('#' starts a comment):
    type:<binary name of the type> <NewSimpleName>
    enum:<CONSTANT> <NEW_CONSTANT>
    <oldName> <newName>                 every declaration with that name
    <oldName>@<kind> <newName>          only that kind (method, field, component, variable), where the meaning differs
A name without a decision is left as it is, and listed.

The slice: the lines of "java tools/JavaRename.java all <jar>" kept for this slice (kind, owner, name, file:line).

Usage: python3 tools/java_names_expand.py decisions.txt slice.txt types-out.txt names-out.txt
"""
import sys

decisions, slice_file, types_out, names_out = sys.argv[1:5]
types, enums, names, by_kind = {}, {}, {}, {}
for raw in open(decisions, encoding="utf-8"):
    line = raw.split("#", 1)[0].strip()
    if not line:
        continue
    old, new = line.split()
    if old.startswith("type:"):
        types[old[len("type:"):]] = new
    elif old.startswith("enum:"):
        enums[old[len("enum:"):]] = new
    elif "@" in old:
        name, kind = old.split("@")
        by_kind[(name, kind)] = new
    else:
        names[old] = new


def owner_after(owner):
    """The owner's binary name after the type pass: every renamed segment takes its new simple name."""
    parts = owner.split("$")
    out = [parts[0]]
    for i in range(1, len(parts)):
        out.append(types.get("$".join(parts[: i + 1]), parts[i]))
    return "$".join(out)


selectors, left = [], set()
for raw in open(slice_file, encoding="utf-8"):
    kind, owner, name, place = raw.rstrip("\n").split("\t")
    if kind in ("type", "ctor"):
        continue
    if kind == "enumconst":
        new = enums.get(name)
        selector = f"enum:{owner_after(owner)}#{name}" if new else None
    else:
        new = by_kind.get((name, kind)) or names.get(name)
        file, line = place.rsplit(":", 1)
        selector = (f"local:{file}:{line}:{name}" if kind == "variable" else f"member:{owner_after(owner)}#{name}") if new else None
    if not selector:
        left.add(name)
        continue
    entry = f"{selector} {new}"
    if entry not in selectors:
        selectors.append(entry)

with open(types_out, "w", encoding="utf-8") as t:
    for binary, new in types.items():
        t.write(f"type:{binary} {new}\n")
with open(names_out, "w", encoding="utf-8") as n:
    for s in selectors:
        n.write(s + "\n")
print(f"types {len(types)}, selectors {len(selectors)}; left as they are: {' '.join(sorted(left))}")
