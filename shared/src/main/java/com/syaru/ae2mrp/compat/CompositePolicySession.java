package com.syaru.ae2mrp.compat;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import com.syaru.ae2mrp.core.DistributionMode;
import com.syaru.ae2mrp.core.StrictDistributor;
import com.syaru.ae2mrp.pattern.ControlPattern;
import com.syaru.ae2mrp.pattern.ControlReachability;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The composite controls one ACO calculation can reach, captured on the server thread when ACO opens
 * the calculation. ACO asks it how to split the demand of a controlled output between that output's
 * source patterns; the split is the routes' exact output apportionment, in BigInteger.
 */
public final class CompositePolicySession {
  /** One control: its mode, routes and the definitions of its source patterns, route by route. */
  public record Rule(
      DistributionMode mode, List<StrictDistributor.Route> routes, List<AEItemKey> sources) {
    public Rule {
      routes = List.copyOf(routes);
      sources = List.copyOf(sources);
    }

    public static Rule capture(ControlPattern control) {
      var definition = control.definition();
      return new Rule(
          definition.mode(),
          definition.routes(),
          definition.details().stream().map(IPatternDetails::getDefinition).toList());
    }
  }

  /** A split: output amounts by source pattern, and whether more than one path is kept. */
  public record Split(Map<Object, BigInteger> allocations, boolean multiplePaths) {}

  private final Map<AEKey, Rule> rules;
  private final Set<IPatternDetails> blocked = Collections.newSetFromMap(new IdentityHashMap<>());

  private CompositePolicySession(
      Map<AEKey, Rule> rules, Map<AEKey, List<IPatternDetails>> candidates) {
    this.rules = Map.copyOf(rules);
    var parents = new HashMap<AEKey, Set<AEKey>>();
    candidates.forEach(
        (output, patterns) -> {
          for (var pattern : patterns)
            for (var slot : pattern.getInputs())
              for (var input : slot.getPossibleInputs())
                parents.computeIfAbsent(input.what(), ignored -> new HashSet<>()).add(output);
        });
    var pending = new ArrayDeque<>(rules.keySet());
    var seen = new HashSet<AEKey>();
    while (!pending.isEmpty()) {
      var key = pending.removeFirst();
      if (!seen.add(key)) continue;
      blocked.addAll(candidates.getOrDefault(key, List.of()));
      pending.addAll(parents.getOrDefault(key, Set.of()));
    }
  }

  /** The session for {@code root} on {@code service}, or null when no control is reachable. */
  public static CompositePolicySession open(ICraftingService service, AEKey root) {
    if (service instanceof com.syaru.ae2mrp.pattern.CompositeServiceAccess hooks
        && !hooks.ae2mrp$hasControls()) return null;
    var controls = ControlReachability.collect(service, root);
    if (controls.isEmpty()) return null;
    var rules = new LinkedHashMap<AEKey, Rule>();
    var candidates = new LinkedHashMap<AEKey, List<IPatternDetails>>();
    controls.forEach(
        (key, control) -> {
          if (service.canEmitFor(key))
            throw new IllegalArgumentException("COMPOSITE_EMITTER_CONFLICT");
          rules.put(key, Rule.capture(control));
          candidates.put(key, List.copyOf(service.getCraftingFor(key)));
        });
    return new CompositePolicySession(rules, candidates);
  }

  /** Whether the policy says every one of {@code controls} in full: their splits probe no capacity. */
  public static boolean exact(java.util.Collection<ControlPattern> controls) {
    return controls.stream().allMatch(c -> c.definition().mode() == DistributionMode.STRICT);
  }

  /** Whether {@code pattern} makes a controlled output or something a controlled output needs. */
  public boolean blocksAggregate(Object pattern) {
    return pattern instanceof IPatternDetails details && blocked.contains(details);
  }

  public boolean isControlledOutput(Object output) {
    return output instanceof AEKey key && rules.containsKey(key);
  }

  /**
   * How {@code demand} of {@code output} splits between {@code candidates}, or null when the output
   * is not controlled. ADAPTIVE keeps its preferred shares: contract 4 cannot probe a route's
   * capacity, so a route that cannot make its share leaves that part missing, as STRICT does.
   */
  public Split distribute(Object output, BigInteger demand, List<?> candidates) {
    var rule = output instanceof AEKey key ? rules.get(key) : null;
    if (rule == null || demand == null || demand.signum() <= 0) return null;
    var byDefinition = new HashMap<AEItemKey, Object>();
    for (var candidate : candidates)
      if (candidate instanceof IPatternDetails details)
        byDefinition.put(details.getDefinition(), candidate);
    var allocations = new LinkedHashMap<Object, BigInteger>();
    for (var allocation : StrictDistributor.distribute(demand, rule.routes()).allocations()) {
      if (allocation.target().signum() == 0) continue;
      var identity = rule.sources().get(allocation.index());
      var pattern = byDefinition.get(identity);
      if (pattern == null)
        throw new IllegalStateException("SOURCE_PATTERN_NOT_ON_NETWORK: " + identity);
      allocations.put(pattern, allocation.target());
    }
    return new Split(allocations, rule.mode() == DistributionMode.ADAPTIVE || allocations.size() > 1);
  }
}
