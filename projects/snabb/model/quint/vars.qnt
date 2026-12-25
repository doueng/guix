// -*- mode: quint; -*-
module vars {
  pure val Nss = Set("user", "lib")
  pure val Syms = Set("f", "m")
  pure val Vals = Set(1, 2)
  const Gens: int

  type VarKey = { ns: str, sym: str, gen: int }
  type VarObj = { root: int, macro: bool }
  type Code = Via(VarKey) | Expanded(int) | Unresolved

  var current: str
  var mappings: str -> (str -> VarKey)
  var objs: VarKey -> VarObj
  var gens: (str, str) -> int
  var code: List[Code]
  var err: str

  action init = all {
    current' = "user", mappings' = Nss.mapBy(_ => Map()), objs' = Map(),
    gens' = tuples(Nss, Syms).mapBy(_ => 0), code' = [], err' = "",
  }

  def own(n: str, s: str): bool = mappings.get(n).keys().contains(s) and mappings.get(n).get(s).ns == n
  def mapped(n: str, s: str): bool = mappings.get(n).keys().contains(s)

  action define(s: str, v: int, isMacro: bool): bool = all {
    current == "user" or s == "f",
    current' = current, code' = code,
    if (mapped(current, s) and not(own(current, s)))
      all { err' = "already refers to", mappings' = mappings, objs' = objs, gens' = gens }
    else if (own(current, s))
      val k = mappings.get(current).get(s)
      all { objs' = objs.set(k, { root: v, macro: isMacro }), mappings' = mappings, gens' = gens, err' = "" }
    else all {
      gens.get((current, s)) < Gens,
      val k = { ns: current, sym: s, gen: gens.get((current, s)) }
      all {
        objs' = objs.put(k, { root: v, macro: isMacro }),
        mappings' = mappings.setBy(current, m => m.put(s, k)),
        gens' = gens.setBy((current, s), g => g + 1), err' = "",
      }
    },
  }
  action inNs(n: str): bool = all { current' = n, mappings' = mappings, objs' = objs, gens' = gens, code' = code, err' = "" }
  action refer(from: str, s: str): bool = all {
    from == "lib", current == "user", own(from, s), current' = current, objs' = objs, gens' = gens, code' = code,
    mappings' = mappings.setBy(current, m => m.put(s, mappings.get(from).get(s))), err' = "",
  }
  action unmap(s: str): bool = all { current == "user", mapped(current, s),
    mappings' = mappings.setBy(current, m => m.keys().exclude(Set(s)).mapBy(k => m.get(k))),
    current' = current, objs' = objs, gens' = gens, code' = code, err' = "" }
  action analyse(s: str): bool = all {
    code.length() < 2, current' = current, mappings' = mappings, objs' = objs, gens' = gens,
    if (not(mapped(current, s))) all { code' = code.append(Unresolved), err' = "Unable to resolve symbol" }
    else
      val k = mappings.get(current).get(s)
      val o = objs.get(k)
      all { code' = code.append(if (o.macro) Expanded(o.root) else Via(k)), err' = "" },
  }

  action step = any {
    nondet s = Syms.oneOf()
    nondet v = Vals.oneOf()
    nondet n = Nss.oneOf()
    any { define(s, v, s == "m"), inNs(n), refer(n, s), unmap(s), analyse(s) }
  }
  val vs = (current, mappings, objs, gens, code, err)

  def runs(c: Code): int = match c { | Via(k) => objs.get(k).root | Expanded(v) => v | Unresolved => -2 }

  val mappingsLive = Nss.forall(n => mappings.get(n).keys().forall(s => objs.keys().contains(mappings.get(n).get(s))))
  val ownIsHome = Nss.forall(n => mappings.get(n).keys().forall(s =>
    mappings.get(n).get(s).sym == s))
  temporal defKeepsVar = always(orKeep(
    Nss.forall(n => Syms.forall(s => (own(n, s) and next(own(n, s)) and next(err) == "" and next(code) == code)
      implies next(mappings).get(n).get(s) == mappings.get(n).get(s))), vs))
  temporal codeFixed = always(orKeep(code.indices().forall(i => next(code)[i] == code[i]), vs))
}

module small {
  import vars(Gens = 2).*

  run redefSeenTest = init.then(define("f", 1, false)).then(analyse("f")).then(define("f", 2, false))
                          .expect(runs(code[0]) == 2)
  run macroFixedTest = init.then(define("m", 1, true)).then(analyse("m")).then(define("m", 2, true))
                           .expect(runs(code[0]) == 1)
  run unmapNewVarTest = init.then(define("f", 1, false)).then(analyse("f")).then(unmap("f")).then(define("f", 2, false))
                            .expect(runs(code[0]) == 1)
  run referClashTest = init.then(inNs("lib")).then(define("f", 1, false)).then(inNs("user"))
                           .then(define("f", 2, false)).then(refer("lib", "f"))
                           .expect(err == "" and mappings.get("user").get("f").ns == "lib")
}
