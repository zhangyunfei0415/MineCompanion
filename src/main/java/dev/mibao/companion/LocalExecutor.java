package dev.mibao.companion;

import com.google.gson.*;
import net.minecraft.client.Minecraft;

/** One client tick owns one action lane. Model planning cannot overlap a local write action. */
public final class LocalExecutor {
  private static ExecutionPolicy.Lane lane = ExecutionPolicy.Lane.REST;

  private static void interruptInput(String message) {
    interruptInput(message, false);
  }

  private static void interruptInput(String message, boolean preservePausedTasks) {
    FollowControl.suspend(message);
    DutyScheduler.suspend(message);
    NavigationEngine.cancelActive(message);
    if (Actions.job instanceof MiningRouteJob route) route.suspendInput(message);
    if (Actions.job instanceof BaritoneMiningJob mining) mining.interruptedBy(message);
    if (Actions.job instanceof UseHandJob use) use.suspend();
    if (Actions.job instanceof PlatformJob building) building.interruptedBy(message);
    else if (Actions.job instanceof Actions.MoveJob) {
      Actions.job.finish(message);
    } else if (!preservePausedTasks
        && (Actions.job instanceof MaterialPrepJob
            || Actions.job instanceof GenericMachineJob
            || Actions.job instanceof BrewJob
            || Actions.job instanceof CraftBatchJob
            || Actions.job instanceof JeiTransferJob)) {
      Actions.job.finish(message);
    } else if (Actions.job instanceof MiningJob
        || Actions.job instanceof PlaceJob
        || Actions.job instanceof AutoActionJob
        || Actions.job instanceof TargetedInteractionJob
        || Actions.job instanceof CrosshairUseJob
        || Actions.job instanceof BlueprintBuildJob
        || Actions.job instanceof ScaffoldJob
        || Actions.job instanceof BlueprintPrepareJob
        || BlueprintCapture.isCaptureJob(Actions.job)
        || Actions.job instanceof RollbackJob) {
      Actions.job.finish(message);
    } else if (Actions.job instanceof GameInputJob) Actions.job.finish(message);
    PlayerControls.release();
  }

  static void textEntryStarted() {
    String why = "[LOCAL_TEXT_ACTIVE] Physical input reclaimed; interrupted actions are not replayed";
    Agent.cancelForTextEntry(why);
    SoundReflex.relinquish();
    interruptInput(why);
  }

  public static void tick() {
    BlueprintBuildJob.tickPreviews();
    if (LocalDialogue.editing) {
      PlayerControls.release();
      lane = ExecutionPolicy.Lane.PAUSED;
      Perception.tick();
      return;
    }
    var mc = Minecraft.getInstance();
    boolean managing = Panel.managing(mc.gui.screen());
    if (Cooperation.yielding()) {
      SoundReflex.relinquish();
      interruptInput("输入已释放：人工协同介入，请重新观察。");
      lane = ExecutionPolicy.Lane.PAUSED;
      Perception.tick();
      return;
    }
    if (Agent.paused || managing || !Companion.inputFocusPermitted()) {
      SoundReflex.relinquish();
      boolean keepPausedPrep =
          Agent.paused && Agent.enabled && Companion.inputFocusPermitted() && !managing;
      interruptInput("输入已释放：暂停、伙伴面板打开或未授权后台输入。", keepPausedPrep);
      lane = ExecutionPolicy.Lane.PAUSED;
      PlayerControls.release();
      Perception.tick();
      return;
    }
    if (!Agent.enabled) {
      SoundReflex.relinquish();
      interruptInput("输入已释放：AI未接管。");
      lane = ExecutionPolicy.Lane.REST;
      PlayerControls.release();
      Perception.tick();
      return;
    }
    if (!Agent.controlWorldValid()) {
      SoundReflex.relinquish();
      interruptInput("输入已释放：当前世界控制已失效。");
      lane = ExecutionPolicy.Lane.REST;
      PlayerControls.release();
      Perception.tick();
      return;
    }
    if (MiningExpedition.expire()) {
      lane = ExecutionPolicy.Lane.IDLE;
      Perception.tick();
      return;
    }
    if (Agent.session != null && Agent.session.expired()) {
      Agent.expireSession();
      lane = ExecutionPolicy.Lane.IDLE;
      Perception.tick();
      return;
    }
    SoundReflex.sampleDamage();
    if (SoundReflex.deferringWrites()
        && !(Actions.job instanceof EatJob)
        && SoundReflex.tick()) {
      lane = ExecutionPolicy.Lane.RECOVERY;
      Perception.tick();
      return;
    }
    if (HealthRecovery.tick()) {
      if (!HealthRecovery.preservesActiveJob(Actions.job)) {
        interruptInput("输入已释放：进入恢复流程，请重新观察。");
      }
      lane = ExecutionPolicy.Lane.RECOVERY;
      Perception.tick();
      return;
    }
    if (SoundReflex.tick()) {
      interruptInput("输入已释放：触发声音避险撤离，请重新观察。");
      lane = ExecutionPolicy.Lane.RECOVERY;
      Perception.tick();
      return;
    }
    boolean defending = CombatEvidence.defend();
    if (defending) interruptInput("输入已释放：自卫介入，请重新观察。");
    lane =
        ExecutionPolicy.choose(
            Agent.enabled,
            Agent.paused,
            managing,
            !Agent.pendingTool.isBlank(),
            defending,
            mc.gui.screen() != null,
            Actions.job != null,
            Agent.production != null
                || Agent.resource != null
                || Agent.transport != null
                || Agent.restock != null
                || Agent.session != null
                || Agent.busy);
    if (!defending) NavigationEngine.guardAerial();
    if (!defending) Actions.tick();
    Perception.tick();
    if (!defending) Agent.tick();
    if (!defending) {
      if (DutyScheduler.isArmed()) {
        if (mc.gui.screen() != null || HarnessController.busy() || !Agent.task.isBlank()) {
          DutyScheduler.suspend("等待当前任务或界面结束");
          if (FollowControl.active()) FollowControl.suspend("等待当前任务或界面结束");
        } else {
          DutyScheduler.tick();
        }
      } else if (FollowControl.active()) {
        if (mc.gui.screen() != null || HarnessController.busy() || !Agent.task.isBlank())
          FollowControl.suspend("等待当前任务或界面结束");
        else FollowControl.tick();
      } else if (mc.gui.screen() == null && !HarnessController.busy() && Agent.task.isBlank()) {
        DutyScheduler.tickStandby();
      }
    }
  }

  public static JsonObject observe() {
    var o = new JsonObject();
    o.addProperty("lane", lane.name());
    o.addProperty("status", ActionSummary.describe(Actions.status));
    o.addProperty("rule", "权限逐动作检查；本地任务只执行正常玩家操作，菜单事务等待实际同步，模型不重放未确认点击");
    String problem =
        RestockTask.latest != null && RestockTask.latest.outcome.equals("blocked")
            ? RestockTask.latest.problem
            : Actions.status;
    if (Rules.actionFailed(problem)) o.add("recovery_advice", FailureAdvice.json(problem));
    if (Agent.session != null) o.add("work_session", Agent.session.observe());
    o.add("recovery", HealthRecovery.observe());
    o.add("sound_reflex", SoundReflex.observe());
    o.add("follow", FollowControl.status());
    o.add("duty", DutyScheduler.status());
    o.add("pickup", CollectionJob.diagnostic());
    return o;
  }
}
