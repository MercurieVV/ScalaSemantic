package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import com.github.mercurievv.scalasemantic.wire.api
import com.github.mercurievv.scalasemantic.wire.api.*
import ToolResults.{toolDef}

/** The implicit-resolution tools: which givens/implicits apply at a call, and the chain behind one
  * (engine side: `ImplicitService`).
  */
private[mcp] object ImplicitTools:

  def tools(az: Analyzer): List[Tool] =
    List(
      toolDef(
        TypedTool.of[ResolveImplicitsArgs, ResolveImplicitsResult](
          "resolve_implicits",
          "The given/implicit definitions in the index that produce a wanted type (by symbol) — implicit " +
            "resolution that text search cannot do. `chosen` is set when exactly one candidate applies."
        ) { a =>
          TypeSymbol.from(a.`type`).left.map(ToolFailure(_)).flatMap { typeSymbol =>
            val r = az.implicits.resolveImplicits(typeSymbol)
            Right(
              ResolveImplicitsResult(
                `type` = typeSymbol.value,
                chosen = r.chosen.map(_.symbol),
                candidates =
                  r.candidates.toList.map(c => ImplicitCandidateOut(c.target.symbol, c.tpe))
              )
            )
          }
        }
      ),
      toolDef(
        TypedTool.of[TraceImplicitChainArgs, ImplicitChainResult](
          "trace_implicit_chain",
          "The givens that produce a type, plus the implicit dependencies they transitively pull in — " +
            "follows implicit resolution across givens, step by step."
        ) { a =>
          TypeSymbol.from(a.`type`).left.map(ToolFailure(_)).flatMap { typeSymbol =>
            val chain =
              az.implicits.traceImplicitChain(typeSymbol, a.appliedType.filter(_.nonEmpty))
            Right(
              ImplicitChainResult(
                `type` = typeSymbol.value,
                appliedType = a.appliedType,
                steps = chain.steps.toList.map(st =>
                  ImplicitStepOut(
                    st.target.displayName,
                    st.tpe,
                    Option.when(st.dependsOn.nonEmpty)(st.dependsOn.toList)
                  )
                ),
                resolved = chain.resolved.map(ImplicitTreeOut.from)
              )
            )
          }
        }
      )
    )
