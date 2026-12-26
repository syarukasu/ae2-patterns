package com.syaru.ae2mrp.compat;

import appeng.api.networking.IGrid;
import appeng.api.stacks.AEKey;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ACO API v5 contract 4: composite controls as an ACO planner policy. ACO is optional and is never
 * linked: the policy and its sessions implement ACO's interfaces through proxies, so this class
 * loads on every loader with or without ACO. Register once in common setup.
 */
public final class AcoV5PolicyBridge {
  public static final String ID = "ae2mrp:composite_policy";
  private static final String API = "com.syaru.ae2craftingoptimizer.unified.AcoV5";
  private static final String V5 = "com.syaru.ae2craftingoptimizer.v3.api.v5.";
  private static volatile boolean registered;

  private AcoV5PolicyBridge() {}

  /** Registers the policy when ACO with API v5 is installed; does nothing otherwise. */
  public static synchronized void registerIfAvailable() {
    if (registered) return;
    try {
      var loader = AcoV5PolicyBridge.class.getClassLoader();
      var api = Class.forName(API, false, loader);
      if (api.getField("API_VERSION").getInt(null) < 5) return;
      var policyType = Class.forName(V5 + "AcoPlannerPolicySpi", false, loader);
      var sessionType = Class.forName(V5 + "AcoPlannerSession", false, loader);
      var plan = Class.forName(V5 + "AcoDistributionPlan", false, loader);
      var policy =
          proxy(policyType, new Policy(sessionType, plan.getConstructor(Map.class, boolean.class)));
      api.getMethod("registerPlannerPolicy", policyType).invoke(null, policy);
      registered = true;
    } catch (ReflectiveOperationException | LinkageError absent) {
      // No ACO with API v5: composite orders keep this mod's own AE2 path.
    }
  }

  /** Whether ACO accepted the policy. */
  public static boolean registered() {
    return registered;
  }

  /** Fails explicitly when the ACO backend is selected but ACO's API v5 is not there. */
  public static void requireRegistered() {
    if (!registered) throw new IllegalStateException("COMPOSITE_ACO_V5_POLICY_UNAVAILABLE");
  }

  private static Object proxy(Class<?> type, InvocationHandler handler) {
    return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
  }

  private static Object objectMethod(Object self, Method method, Object[] args) {
    return switch (method.getName()) {
      case "equals" -> self == args[0];
      case "hashCode" -> System.identityHashCode(self);
      default -> ID;
    };
  }

  private record Policy(Class<?> sessionType, Constructor<?> plan) implements InvocationHandler {
    @Override
    public Object invoke(Object self, Method method, Object[] args) {
      return switch (method.getName()) {
        case "id" -> ID;
        case "priority" -> 100;
        case "openSession" -> open(args[0], args[1]);
        default -> objectMethod(self, method, args);
      };
    }

    private Optional<Object> open(Object grid, Object root) {
      if (!(grid instanceof IGrid network) || !(root instanceof AEKey key)) return Optional.empty();
      var session = CompositePolicySession.open(network.getCraftingService(), key);
      return session == null
          ? Optional.empty()
          : Optional.of(proxy(sessionType, new Session(session, plan)));
    }
  }

  private record Session(CompositePolicySession session, Constructor<?> plan)
      implements InvocationHandler {
    @Override
    public Object invoke(Object self, Method method, Object[] args)
        throws ReflectiveOperationException {
      return switch (method.getName()) {
        case "blocksAggregate" -> session.blocksAggregate(args[0]);
        case "isControlledOutput" -> session.isControlledOutput(args[0]);
        case "distributeDemand" -> distribute(args[0], (BigInteger) args[1], (List<?>) args[2]);
        default -> objectMethod(self, method, args);
      };
    }

    private Optional<Object> distribute(Object output, BigInteger demand, List<?> candidates)
        throws ReflectiveOperationException {
      var split = session.distribute(output, demand, candidates);
      if (split == null || split.allocations().isEmpty()) return Optional.empty();
      return Optional.of(plan.newInstance(split.allocations(), split.multiplePaths()));
    }
  }
}
