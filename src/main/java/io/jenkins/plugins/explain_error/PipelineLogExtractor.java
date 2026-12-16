package io.jenkins.plugins.explain_error;

import com.google.common.annotations.VisibleForTesting;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.Action;
import hudson.model.Item;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;

import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.graph.BlockEndNode;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graph.FlowGraphWalker;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.actions.ErrorAction;
import org.jenkinsci.plugins.workflow.actions.LabelAction;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.actions.ThreadNameAction;
import org.jenkinsci.plugins.workflow.actions.TimingAction;
import org.jenkinsci.plugins.workflow.actions.WarningAction;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;

import hudson.AbortException;
import hudson.console.AnnotatedLargeText;
import hudson.model.Cause;
import hudson.model.Result;
import hudson.model.Run;
import hudson.remoting.ProxyException;
import hudson.security.ACL;
import hudson.security.ACLContext;
import jenkins.model.CauseOfInterruption;
import jenkins.model.InterruptedBuildAction;
import jenkins.model.Jenkins;
import org.springframework.security.core.Authentication;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Utility for extracting log lines related to a failing build or pipeline step
 * and computing a URL that points back to the error source.
 * <p>
 * For {@link org.jenkinsci.plugins.workflow.job.WorkflowRun} (Pipeline) builds,
 * this class walks the flow graph to locate the node that originally threw the
 * error, reads a limited number of log lines from that step, and records a
 * node-specific URL that can be used to navigate to the failure location.
 * When no failing step log can be found, or when the build is not a pipeline,
 * it falls back to the standard build console log.
 * <p>
 * If the optional {@code pipeline-graph-view} plugin is installed, the
 * generated URL is compatible with its overview page so that consumers can
 * deep-link directly into the failing node from error explanations.
 */
public class PipelineLogExtractor {

    /**
     * The lines put around a step's log name the flow node it came from. The id is where the step
     * sits in the Pipeline, not part of what failed, so {@link FailureFingerprint} leaves it out.
     */
    static final String NODE_HEADER_PREFIX = "### Node ID: ";

    /** The most lines of a step's script that its header shows. */
    static final int MAX_COMMAND_LINES = 10;
    static final String NODE_FOOTER_PREFIX = "### END OF LOG ";
    static final String NODE_MARKER_SUFFIX = " ###";

    private static final Logger LOGGER = Logger.getLogger(PipelineLogExtractor.class.getName());
    /**
     * The Graph View page the Explain Error card is added to, see {@link PipelineGraphViewDecorator}. It has
     * this name in current versions of Graph View only; links ask the build for the page it actually has.
     */
    public static final String URL_NAME = "stages";
    /** The Graph View action behind the page that shows a build's stages and can select one of its nodes. */
    private static final String GRAPH_VIEW_ACTION =
            "io.jenkins.plugins.pipelinegraphview.consoleview.PipelineConsoleViewAction";
    /**
     * Pattern to detect error-related content in build logs.
     * Matches common error indicators: error(s), exception(s), failed, fatal (case-insensitive).
     */
    private static final Pattern ERROR_PATTERN = Pattern.compile(
            "(?i)\\b(errors?|exceptions?|failed|fatal)\\b",
            Pattern.MULTILINE
    );

    /** Lines of context to include before and after each error-pattern match. */
    private static final int ERROR_CONTEXT_LINES = 5;

    /** The fewest log lines a failing step gets; with more failing steps than that allows, the first ones count. */
    static final int MIN_LINES_PER_STEP = 10;

    /** Starts the header line that carries the error a step failed with. */
    static final String ERROR_PREFIX = "Error: ";

    /** The longest error message sent; a step's error is a line or two, not a log. */
    static final int MAX_ERROR_LENGTH = 1000;

    /** Put after the name of a step that fail-fast stopped, in the header of its log. */
    static final String STOPPED_BY_FAIL_FAST =
            " (stopped because another parallel branch failed first; not the cause of the failure)";

    /** Maximum recursion depth when following downstream (sub-job) failures. */
    private static final int MAX_DOWNSTREAM_DEPTH = 5;

    /** Hard cap for recent builds scanned per job when falling back to UpstreamCause lookup. */
    private static final int MAX_UPSTREAM_CAUSE_CANDIDATES_PER_JOB = 100;

    private boolean isGraphViewPluginAvailable = false;
    private transient String url;
    private transient Run<?, ?> run;
    private int maxLines;
    private int downstreamDepth;
    private final boolean collectDownstreamLogs;
    private final Pattern downstreamJobPattern;
    private final Authentication authentication;
    private final ExtractionStats stats;
    /** Only the lines it matches are read from the failing steps and the console; the whole log is searched. */
    @CheckForNull
    private Pattern logPattern;
    private boolean logPatternMatchedNothing;

    public record ExtractionResult(
            List<String> logLines,
            @CheckForNull String url,
            boolean fallbackToBuildLog,
            boolean foundFailingNode,
            @CheckForNull String primaryNodeId,
            boolean downstreamCollectionEnabled,
            int downstreamMatchedCount,
            int downstreamReusedExplanationCount,
            int downstreamPermissionSkippedCount,
            int failedStepCount,
            boolean logPatternMatchedNothing) {

        public ExtractionResult {
            logLines = List.copyOf(logLines);
        }

        public int getExtractedLineCount() {
            return logLines.size();
        }
    }

    private static final class ExtractionStats {
        private int downstreamMatchedCount;
        private int downstreamReusedExplanationCount;
        private int downstreamPermissionSkippedCount;

        void reset() {
            downstreamMatchedCount = 0;
            downstreamReusedExplanationCount = 0;
            downstreamPermissionSkippedCount = 0;
        }
    }

    /**
     * The last {@code maxLines} lines of a step's log, or of the lines the log pattern matches. See
     * {@link LogLines}: annotations and colour codes are taken out, and memory stays bounded.
     *
     * @return the lines, or an empty list if there are none or the log cannot be read
     */
    private List<String> readLimitedLog(AnnotatedLargeText<? extends FlowNode> logText, int maxLines,
                                        @CheckForNull Pattern pattern) {
        try {
            return LogLines.read(logText, maxLines, pattern);
        } catch (IOException e) {
            LOGGER.severe("Unable to serialize the flow node log: " + e.getMessage());
        }
        return Collections.emptyList();
    }

    /**
     * Prepends execution metadata (Node ID, Name, Start Time) and appends a closing tag
     * to a list of log lines.
     * <p>
     * This structured bracketing establishes a temporal timeline and context boundary,
     * making it easier for AI models or log parsers to distinguish this specific
     * execution's output from other interleaved parallel executions.
     *
     * @param node The Jenkins FlowNode containing the execution context and timing.
     * @param logs The existing list of log lines for this node. If null, a new list is initialized.
     * @param stoppedByFailFast whether the step was stopped because another parallel branch failed first;
     *                          the node name says so, so that the model does not take it for the cause
     * @param error the message of the error the step failed with, or {@code null}. Jenkins writes it to the
     *              console only once the build is over, after {@code post} has run, so it may be the only
     *              trace of the cause, as for a {@code withCredentials} step with an unknown credentials ID
     */
    private void addHeaderLog(FlowNode node, List<String> logs, boolean stoppedByFailFast,
                              @CheckForNull String error) {
        long startTimeMillis = TimingAction.getStartTime(node);
        String formattedStart = "Unknown Start Time";

        if (startTimeMillis > 0) {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
            formattedStart = sdf.format(new Date(startTimeMillis));
        }

        List<String> header = new ArrayList<>();
        header.add(NODE_HEADER_PREFIX + node.getId() + NODE_MARKER_SUFFIX);
        header.add("Node Name: " + node.getDisplayName() + (stoppedByFailFast ? STOPPED_BY_FAIL_FAST : ""));
        String stage = stageOf(node);
        if (stage != null) {
            header.add("Stage: " + stage);
        }
        header.addAll(commandOf(node));
        header.add("Start Time: " + formattedStart);
        if (error != null) {
            header.add(ERROR_PREFIX + error);
        }
        header.add("--- LOG CONTENT ---");

        logs.addAll(0, header);
        logs.add(NODE_FOOTER_PREFIX + node.getId() + NODE_MARKER_SUFFIX);
    }

    /**
     * The stages and parallel branches a step runs in, outermost first: {@code Build / lint}. {@code null} for a
     * step outside any stage.
     */
    @CheckForNull
    static String stageOf(FlowNode node) {
        List<String> names = new ArrayList<>();
        for (FlowNode block : node.getEnclosingBlocks()) {
            LabelAction label = block.getPersistentAction(LabelAction.class);
            if (label != null) {
                names.add(0, label instanceof ThreadNameAction thread ? thread.getThreadName()
                        : label.getDisplayName());
            }
        }
        return names.isEmpty() ? null : String.join(" / ", names);
    }

    /**
     * What the step was asked to run, as the Pipeline recorded it: the script of {@code sh}, the message of
     * {@code error}. A long script is cut short.
     */
    static List<String> commandOf(FlowNode node) {
        String arguments = ArgumentsAction.getStepArgumentsAsString(node);
        if (arguments == null || arguments.isBlank()) {
            return List.of();
        }
        List<String> lines = withoutSharedIndent(arguments).stream().map(LogLines::clean).toList();
        if (lines.size() == 1) {
            return List.of("Command: " + lines.get(0));
        }
        List<String> command = new ArrayList<>();
        command.add("Command:");
        lines.stream().limit(MAX_COMMAND_LINES).forEach(line -> command.add("    " + line));
        if (lines.size() > MAX_COMMAND_LINES) {
            command.add("    [" + (lines.size() - MAX_COMMAND_LINES) + " more lines]");
        }
        return command;
    }

    /**
     * The lines of a script without the blank lines around it and without the indentation all its lines share,
     * which a script written inside a Jenkinsfile takes from the Jenkinsfile.
     */
    static List<String> withoutSharedIndent(String script) {
        List<String> lines = new ArrayList<>(script.lines().map(String::stripTrailing).toList());
        while (!lines.isEmpty() && lines.get(0).isEmpty()) {
            lines.remove(0);
        }
        while (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        int indent = lines.stream().filter(line -> !line.isEmpty())
                .mapToInt(line -> line.length() - line.stripLeading().length()).min().orElse(0);
        return lines.stream().map(line -> line.isEmpty() ? line : line.substring(indent)).toList();
    }

    /**
     * Finds the most recent (lowest) common ancestor for a given set of Jenkins Pipeline FlowNodes.
     * <p>
     * Jenkins pipeline execution forms a Directed Acyclic Graph (DAG). This method calculates the
     * intersection of all upstream ancestors for the provided nodes. It then determines the "nearest"
     * common ancestor by finding the node in that intersection with the highest integer ID,
     * as Jenkins assigns monotonically increasing integer strings as IDs during pipeline execution.
     * </p>
     *
     * @param nodes A {@link Set} of {@link FlowNode} objects for which to find the common ancestor.
     * @return The {@link FlowNode} representing the nearest common ancestor, or {@code null} if
     * the input set is null, empty, or if no common ancestor exists.
     */
    public FlowNode findCommonAncestor(Set<FlowNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return null;
        }

        Iterator<FlowNode> iterator = nodes.iterator();
        Set<FlowNode> commonAncestors = getAncestors(iterator.next());

        while (iterator.hasNext()) {
            commonAncestors.retainAll(getAncestors(iterator.next()));
        }

        if (commonAncestors.isEmpty()) {
            return null;
        }

        FlowNode nearestAncestor = null;
        int highestId = -1;

        for (FlowNode node : commonAncestors) {
            int currentId = Integer.parseInt(node.getId());
            if (currentId > highestId) {
                highestId = currentId;
                nearestAncestor = node;
            }
        }

        return nearestAncestor;
    }

    /**
     * Traverses the pipeline graph upstream to gather all parent nodes of a given FlowNode.
    * <p>
    * This method uses a Breadth-First Search (BFS) algorithm to safely navigate up the
    * pipeline DAG without encountering stack overflow issues on deeply nested pipelines.
    * </p>
    *
    * @param startNode The {@link FlowNode} from which to begin the upstream traversal.
    * @return A {@link Set} containing the starting node and all of its upstream ancestors.
    */
    private Set<FlowNode> getAncestors(FlowNode startNode) {
        Set<FlowNode> ancestors = new HashSet<>();
        Queue<FlowNode> queue = new LinkedList<>();

        queue.add(startNode);

        while (!queue.isEmpty()) {
            FlowNode current = queue.poll();
            if (ancestors.add(current)) {
                queue.addAll(current.getParents());
            }
        }
        return ancestors;
    }

    /**
     * Handles the {@code catchError + sh(returnStatus:true) + error()} pipeline pattern.
     * <p>
     * In this pattern, the {@code error()} step records an {@link ErrorAction} but has no
     * {@link LogAction} — the actual failure output lives in the preceding {@code sh} step,
     * which ran with {@code returnStatus:true} so it never threw an exception and carries
     * no {@link ErrorAction}.
     * <p>
     * This method checks the immediate parent of the {@code error()} node. It only proceeds
     * when there is exactly one parent (ruling out parallel-merge join points where the
     * relevant log cannot be determined unambiguously).
     *
     * @param errorOrigin the {@code error()} step node (has {@link ErrorAction}, no {@link LogAction})
     * @return the immediate parent node if it has a {@link LogAction}, or {@code null} otherwise
     */
    private FlowNode findImmediateParentWithLog(FlowNode errorOrigin) {
        // Go one level up, only if errorOrigin has exactly one parent.
        // If there are multiple parents we are at a parallel-merge join point and
        // cannot determine which parent's log is relevant.
        List<FlowNode> parents = errorOrigin.getParents();
        if (parents.size() == 1) {
            FlowNode parent = parents.get(0);
            if (parent.getAction(LogAction.class) != null) {
                return parent;
            }
        }
        return null;
    }

    /**
     * Extracts the log output of the step(s) that caused the pipeline failure,
     * combining results from multiple strategies so that parallel failures
     * (e.g. both a Rspec test failure and a RuboCop offense) are all captured.
     * <ol>
     *   <li><b>Strategy 1 — ErrorAction multi-collect:</b> walks the FlowGraph and collects
     *       logs from <em>all</em> nodes with {@link ErrorAction} and an associated
     *       {@link LogAction} (explicit uncaught exceptions). Unlike the original single-return
     *       approach, this accumulates logs from every failing step up to {@code maxLines}
     *       total, covering parallel failures such as multiple Rspec pod crashes.
     *       When a failing node has no {@link LogAction} (e.g. the {@code error()} step in a
     *       {@code catchError + sh(returnStatus:true) + error()} pipeline), the immediate
     *       parent node is checked and used if, and only if, there is exactly one parent
     *       and it has a {@link LogAction}.</li>
     * </ol>
     * Falls back to {@code run.getLog(maxLines)} (last N lines of console) only if all
     * strategies produce no results.
     *
     * @return A non-null list of log lines combining all relevant failure output, capped at
     *         {@code maxLines}.
     * @throws IOException if there is an error reading the build logs.
     */
    public List<String> getFailedStepLog() throws IOException {
        return extractFailedStepLog().logLines();
    }

    /**
     * Extracts log lines from a specific flow node identified by its node ID.
     * Used by the Pipeline Graph View integration to extract logs for the
     * node that the user selected.
     * <p>
     * When the target node itself has no {@link LogAction}:
     * <ul>
     *   <li>For a block node (e.g. a stage selected in the graph view), the
     *       log of the failing node <em>enclosed</em> by the block is used —
     *       the failure lives inside the block, not before it.</li>
     *   <li>For a step node, the immediate parent is checked to support the
     *       {@code catchError + sh(returnStatus:true) + error()} pattern.</li>
     * </ul>
     *
     * @param nodeId the flow node ID to extract logs from
     * @return the log lines for the specified node, or an empty list if the
     *         node is not found, is not a {@link WorkflowRun}, or has no log
     * @throws IOException if there is an error reading the log
     */
    public List<String> extractNodeLog(String nodeId) throws IOException {
        if (!(run instanceof WorkflowRun)) {
            return Collections.emptyList();
        }
        FlowExecution execution = ((WorkflowRun) run).getExecution();
        if (execution == null) {
            return Collections.emptyList();
        }

        FlowNode target = null;
        for (FlowNode node : new FlowGraphWalker(execution)) {
            if (node.getId().equals(nodeId)) {
                target = node;
                break;
            }
        }
        if (target == null) {
            return Collections.emptyList();
        }

        logPatternMatchedNothing = false;
        List<FailedStep> steps;
        LogAction targetLogAction = target.getAction(LogAction.class);
        if (targetLogAction != null && hasLogContent(targetLogAction)) {
            steps = List.of(new FailedStep(target, targetLogAction, false, errorMessage(target.getError())));
        } else if (target instanceof BlockStartNode) {
            // A block node's failure output lives in the nodes it encloses: every one that failed, as in
            // a stage whose parallel branches failed
            steps = findFailedEnclosedSteps(execution, nodeId);
        } else {
            // A step node's missing log may live in its immediate parent
            // (catchError + sh(returnStatus:true) + error() pattern).
            // Also enter this branch when the target has a LogAction but its
            // content is empty (e.g. the error() step creates a node with a
            // LogAction that carries no output).
            FlowNode parent = findImmediateParentWithLog(target);
            String error = errorMessage(target.getError());
            if (parent != null) {
                steps = List.of(new FailedStep(parent, parent.getAction(LogAction.class), false, error));
            } else if (error != null) {
                // A step that failed without a log of its own, such as withCredentials with an unknown ID
                steps = List.of(new FailedStep(target, null, false, error));
            } else {
                steps = List.of();
            }
        }

        List<String> lines = new ArrayList<>();
        appendStepLogs(steps, logPattern, lines, new LinkedHashSet<>());
        if (lines.isEmpty() && logPattern != null) {
            logPatternMatchedNothing = true;
            appendStepLogs(steps, null, lines, new LinkedHashSet<>());
        }
        if (lines.isEmpty()) {
            return Collections.emptyList();
        }
        setUrl(nodeId);
        return lines;
    }

    /**
     * Finds the failed nodes (ones with an {@link ErrorAction}, or a
     * {@link WarningAction} with result {@link Result#FAILURE}) that are
     * enclosed by the given block node and carry a {@link LogAction}.
     * When a failed node itself has no log (e.g. an {@code error()} step),
     * its immediate parent is used if it has a log and lives inside the same
     * block.
     *
     * @param execution the flow execution to search
     * @param blockId   the ID of the enclosing block node (e.g. a stage)
     * @return the enclosed failed nodes with a log, in the order the graph is walked
     */
    private List<FailedStep> findFailedEnclosedSteps(FlowExecution execution, String blockId) {
        List<FailedStep> steps = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (FlowNode node : new FlowGraphWalker(execution)) {
            if (!isEnclosedBy(node, blockId) || !isFailedFlowNode(node)) {
                continue;
            }
            ErrorAction error = node.getError();
            String message = errorMessage(error);
            FlowNode logNode = node;
            LogAction nodeLogAction = node.getAction(LogAction.class);
            if (nodeLogAction == null || !hasLogContent(nodeLogAction)) {
                FlowNode parent = findImmediateParentWithLog(node);
                if (parent != null && isEnclosedBy(parent, blockId)) {
                    logNode = parent;
                    nodeLogAction = parent.getAction(LogAction.class);
                } else if (message != null && error.getError() != null
                        && isOrigin(resolveOrigin(error.getError(), execution), node)) {
                    // The step failed without a log of its own; its error is all there is to send. A block
                    // step counts once, by its start node, not once more by its end node
                    logNode = blockStart(node);
                    nodeLogAction = null;
                } else {
                    continue;
                }
            }
            if (seen.add(logNode.getId())) {
                boolean stoppedByFailFast = error != null && isStoppedByFailFast(error.getError());
                steps.add(new FailedStep(logNode, nodeLogAction, stoppedByFailFast, message));
            }
        }
        return steps;
    }

    /** Whether the error that failed {@code node} was thrown there, counting a block's start and end as one. */
    private static boolean isOrigin(@CheckForNull FlowNode origin, FlowNode node) {
        return origin != null && blockStart(origin).equals(blockStart(node));
    }

    /** The start node of a block's end node, so that a block counts once; any other node as it is. */
    private static FlowNode blockStart(FlowNode node) {
        return node instanceof BlockEndNode<?> end ? end.getStartNode() : node;
    }

    /** Whether the step failed with an error and wrote nothing, so that its error is all there is to send. */
    private static boolean hasOnlyError(FailedStep step) {
        LogAction logAction = step.logAction();
        return step.error() != null && (logAction == null || !hasLogContent(logAction));
    }

    private static boolean hasLogContent(LogAction logAction) {
        return logAction.getLogText().length() > 0;
    }

    private static boolean isFailedFlowNode(FlowNode node) {
        if (node.getError() != null) {
            return true;
        }
        WarningAction warn = node.getAction(WarningAction.class);
        return warn != null && warn.getResult() == Result.FAILURE;
    }

    private static boolean isEnclosedBy(FlowNode node, String blockId) {
        for (FlowNode enclosing : node.getEnclosingBlocks()) {
            if (enclosing.getId().equals(blockId)) {
                return true;
            }
        }
        return false;
    }

    public ExtractionResult extractFailedStepLog() throws IOException {
        return extractFailedStepLog(true);
    }

    private ExtractionResult extractFailedStepLog(boolean resetStats) throws IOException {
        if (resetStats) {
            stats.reset();
        }
        logPatternMatchedNothing = false;

        List<FailedStep> failedSteps = List.of();
        if (this.run instanceof WorkflowRun) {
            FlowExecution execution = ((WorkflowRun) this.run).getExecution();
            if (execution != null) {
                failedSteps = findFailedSteps(execution);
            }
        }

        List<String> accumulated = new ArrayList<>();
        Set<FlowNode> nodes = new LinkedHashSet<>();
        appendStepLogs(failedSteps, logPattern, accumulated, nodes);
        boolean fallbackToBuildLog = accumulated.isEmpty();
        if (fallbackToBuildLog) {
            accumulated.addAll(readBuildLog(logPattern));
        }
        if (accumulated.isEmpty() && logPattern != null) {
            // Better the lines the pattern was meant to narrow down than no explanation at all
            logPatternMatchedNothing = true;
            appendStepLogs(failedSteps, null, accumulated, nodes);
            fallbackToBuildLog = accumulated.isEmpty();
            if (fallbackToBuildLog) {
                accumulated.addAll(readBuildLog(null));
            }
        }

        String primaryNodeId = nodes.isEmpty() ? null : nodes.iterator().next().getId();
        if (nodes.size() > 1) {
            FlowNode ancestor = findCommonAncestor(nodes);
            if (ancestor != null) {
                primaryNodeId = ancestor.getId();
            }
        }
        setUrl(fallbackToBuildLog ? null : primaryNodeId);

        // Collect logs from failed downstream (sub-job) builds, recursively
        if (collectDownstreamLogs && downstreamDepth == 0) {
            Set<String> visitedRunIds = new HashSet<>();
            visitedRunIds.add(run.getParent().getFullName() + "#" + run.getNumber());
            collectDownstreamLogs(accumulated, visitedRunIds);
        }

        return new ExtractionResult(
                accumulated,
                url,
                fallbackToBuildLog,
                primaryNodeId != null,
                primaryNodeId,
                collectDownstreamLogs && downstreamJobPattern != null,
                stats.downstreamMatchedCount,
                stats.downstreamReusedExplanationCount,
                stats.downstreamPermissionSkippedCount,
                nodes.size(),
                logPatternMatchedNothing);
    }

    /**
     * The steps that failed the build, with the log each failure is in. Each origin counts once, in the
     * order the graph is walked.
     * <p>
     * When a failing node has no {@link LogAction} (e.g. the {@code error()} step in a
     * {@code catchError + sh(returnStatus:true) + error()} pipeline), the immediate parent node is used if,
     * and only if, there is exactly one parent and it has a {@link LogAction}.
     */
    private List<FailedStep> findFailedSteps(FlowExecution execution) {
        List<FailedStep> steps = new ArrayList<>();
        Set<String> seenOriginIds = new HashSet<>();
        for (FlowNode node : new FlowGraphWalker(execution)) {
            ErrorAction errorAction = node.getError();
            FlowNode origin = null;
            if (errorAction == null) {
                WarningAction warn = node.getAction(WarningAction.class);
                if (warn != null) {
                    if (warn.getResult() != Result.FAILURE) {
                        continue;
                    }
                    origin = node;
                }
            } else {
                origin = resolveOrigin(errorAction.getError(), execution);
                if (origin != null) {
                    origin = blockStart(origin);
                }
                if (origin == null || seenOriginIds.contains(origin.getId())) {
                    continue;
                }
            }
            if (origin == null) {
                continue;
            }
            LogAction logAction = origin.getAction(LogAction.class);
            if ((logAction == null || !hasLogContent(logAction)) && errorAction != null) {
                FlowNode immediateParent = findImmediateParentWithLog(origin);
                if (immediateParent != null && !seenOriginIds.contains(immediateParent.getId())) {
                    origin = immediateParent;
                    logAction = immediateParent.getAction(LogAction.class);
                }
            }
            String error = errorMessage(errorAction);
            if (logAction == null && error == null) {
                continue;
            }
            // A step without a log, such as withCredentials with an unknown credentials ID, is still sent:
            // its error is the cause, and the console has it only once the build is over
            seenOriginIds.add(origin.getId());
            steps.add(new FailedStep(origin, logAction,
                    errorAction != null && isStoppedByFailFast(errorAction.getError()), error));
        }
        return steps;
    }

    /**
     * Appends the logs of failed steps, each with a header naming its node, and shares {@link #maxLines} out
     * among them: the last lines of one long log must not crowd out another step that failed too, as with
     * parallel branches. A step that has fewer lines than its share leaves the rest to the others. Steps
     * stopped by fail-fast come last, and at most as many steps as can get {@link #MIN_LINES_PER_STEP} lines.
     *
     * @param included the nodes whose logs were appended
     */
    private void appendStepLogs(List<FailedStep> steps, @CheckForNull Pattern pattern, List<String> lines,
                                Set<FlowNode> included) {
        List<FailedStep> ordered = new ArrayList<>(steps);
        ordered.sort(Comparator.comparing(FailedStep::stoppedByFailFast));
        int room = Math.max(1, maxLines / MIN_LINES_PER_STEP);
        List<FailedStep> read = new ArrayList<>();
        List<List<String>> logs = new ArrayList<>();
        for (FailedStep step : ordered) {
            if (read.size() >= room) {
                break;
            }
            LogAction logAction = step.logAction();
            List<String> log = logAction == null ? new ArrayList<>()
                    : readLimitedLog(logAction.getLogText(), maxLines, pattern);
            if (!log.isEmpty() || hasOnlyError(step)) {
                read.add(step);
                logs.add(log);
            }
        }
        int[] shares = share(logs.stream().mapToInt(List::size).toArray(), maxLines);
        for (int i = 0; i < read.size(); i++) {
            List<String> log = logs.get(i);
            if (shares[i] == 0 && !log.isEmpty()) {
                continue;
            }
            List<String> stepLog = new ArrayList<>(log.subList(log.size() - shares[i], log.size()));
            FailedStep step = read.get(i);
            addHeaderLog(step.node(), stepLog, step.stoppedByFailFast(), step.error());
            lines.addAll(stepLog);
            included.add(read.get(i).node());
        }
    }

    /**
     * Shares {@code budget} lines out among logs of the given sizes: each gets as much as an even share of
     * what is left, and a log shorter than that leaves the rest to the others.
     *
     * @return the lines each log gets, in the order of {@code sizes}
     */
    static int[] share(int[] sizes, int budget) {
        int[] shares = new int[sizes.length];
        Integer[] bySize = new Integer[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            bySize[i] = i;
        }
        Arrays.sort(bySize, Comparator.comparingInt(i -> sizes[i]));
        int left = budget;
        for (int k = 0; k < bySize.length; k++) {
            int i = bySize[k];
            shares[i] = Math.min(sizes[i], left / (bySize.length - k));
            left -= shares[i];
        }
        return shares;
    }

    /** The last lines of the build's whole console, or of the lines {@code pattern} matches. */
    private List<String> readBuildLog(@CheckForNull Pattern pattern) throws IOException {
        return LogLines.read(run.getLogText(), run.getCharset(), maxLines, pattern);
    }

    /**
     * Whether the error is the one Pipeline puts into a parallel branch that is still running when another
     * branch fails, with {@code failFast}: the branch did not fail by itself.
     */
    static boolean isStoppedByFailFast(@CheckForNull Throwable error) {
        if (error == null) {
            return false;
        }
        if (error.getClass().getName().endsWith("ParallelStep$FailFastException")) {
            return true;
        }
        return error instanceof FlowInterruptedException interruption && interruption.getCauses().stream()
                .anyMatch(cause -> cause.getClass().getName().endsWith("ParallelStep$FailFastCause"));
    }

    /**
     * A step whose failure is explained, the log it is in ({@code null} when it has none), whether fail-fast
     * stopped it, and the message of the error it failed with.
     */
    private record FailedStep(FlowNode node, @CheckForNull LogAction logAction, boolean stoppedByFailFast,
                              @CheckForNull String error) {
    }

    /**
     * The message of the error a step failed with, as one line, or {@code null} when there is nothing that
     * says why: no error, a branch stopped by fail-fast, or an interruption such as an abort.
     * <p>
     * An {@link AbortException} is a failure Jenkins reports by its message alone, such as
     * {@code Could not find credentials entry with ID 'x'}; for any other error its class says what kind.
     */
    @CheckForNull
    static String errorMessage(@CheckForNull ErrorAction errorAction) {
        Throwable error = errorAction == null ? null : errorAction.getError();
        if (error == null || error instanceof FlowInterruptedException || isStoppedByFailFast(error)) {
            return null;
        }
        // ErrorAction keeps an error it cannot store as a ProxyException, whose message is the original's
        String message = error instanceof AbortException || error instanceof ProxyException
                ? error.getMessage() : error.toString();
        if (message == null || message.isBlank()) {
            return null;
        }
        message = message.strip().replaceAll("\\s*\\R\\s*", " ");
        return message.length() > MAX_ERROR_LENGTH ? message.substring(0, MAX_ERROR_LENGTH) + "..." : message;
    }

    /**
     * Finds the {@link FlowNode} that originally threw the given error within the given execution.
     * <p>
     * Delegates to {@link ErrorAction#findOrigin}. Package-private to allow overriding in unit
     * tests via Mockito {@code spy}, so that the null-origin and duplicate-origin branches of
     * the Strategy 1 loop can be exercised without depending on specific Jenkins CPS behaviour.
     *
     * @param error     the throwable stored in the node's {@link ErrorAction}
     * @param execution the current flow execution to search
     * @return the origin {@link FlowNode}, or {@code null} if not found
     */
    FlowNode resolveOrigin(Throwable error, FlowExecution execution) {
        return ErrorAction.findOrigin(error, execution);
    }

    /**
     * Points "View failure output" at the failing node on the build's Graph View page, or at the console
     * when there is no node to point at or no such page: a Freestyle build, a Pipeline whose failing step
     * was not found, or Graph View not installed.
     */
    private void setUrl(@CheckForNull String node)
    {
        // Without a root URL configured, a link from the Jenkins root still leads to the page
        String rootUrl = Objects.requireNonNullElse(Jenkins.get().getRootUrl(), "/");
        String graphViewPage = node != null ? graphViewPage() : null;
        if (graphViewPage != null) {
            url = rootUrl + run.getUrl() + graphViewPage + "?selected-node=" + node;
        } else {
            url = rootUrl + run.getUrl() + "console";
        }
    }

    /**
     * The URL name of the build's Graph View page that selects a node, or {@code null} when the build has
     * none. Current versions of Graph View call it {@code stages}, older ones {@code pipeline-overview}, so
     * the page is asked for rather than assumed.
     */
    @CheckForNull
    private String graphViewPage() {
        if (!isGraphViewPluginAvailable) {
            return null;
        }
        for (Action action : run.getAllActions()) {
            if (GRAPH_VIEW_ACTION.equals(action.getClass().getName())) {
                return action.getUrlName();
            }
        }
        return null;
    }

    /**
     * Returns the URL associated with the extracted log.
     * <p>
     * When {@link #getFailedStepLog()} finds a failed pipeline step with an attached log and the
     * {@code pipeline-graph-view} plugin is available, this will point to the build's Graph View page with the
     * failing node preselected. Otherwise, it falls back to the build's console output URL.
     * </p>
     *
     * @return the Jenkins URL for either the pipeline overview of the failing step or the build console output,
     *         or {@code null} if {@link #getFailedStepLog()} has not been invoked successfully.
     */
    public String getUrl() {
        return this.url;
    }

    /**
     * Reads only the lines of the failing steps, or of the console, that {@code logPattern} finds a match in,
     * searching the whole of each log. When it matches nothing at all, the lines are read without it. Logs of
     * downstream builds are not filtered.
     */
    void setLogPattern(@CheckForNull Pattern logPattern) {
        this.logPattern = logPattern;
    }

    /**
     * The log pattern as the extractor uses it: matched without regard to case, anywhere in a line.
     *
     * @return the pattern, or {@code null} when {@code regex} is blank
     * @throws PatternSyntaxException when {@code regex} is not a regular expression
     */
    @CheckForNull
    static Pattern compileLogPattern(@CheckForNull String regex) {
        return regex == null || regex.isBlank() ? null : Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    /** Whether the last extraction found no line the log pattern matches, and so read the lines without it. */
    boolean isLogPatternMatchedNothing() {
        return logPatternMatchedNothing;
    }

    public PipelineLogExtractor(Run<?, ?> run, int maxLines)
    {
        this(run, maxLines, Jenkins.getAuthentication2(), false, null);
    }

    public PipelineLogExtractor(Run<?, ?> run, int maxLines, boolean collectDownstreamLogs, String downstreamJobPattern)
    {
        this(run, maxLines, Jenkins.getAuthentication2(), collectDownstreamLogs, downstreamJobPattern);
    }

    PipelineLogExtractor(Run<?, ?> run, int maxLines, Authentication authentication,
                         boolean collectDownstreamLogs, String downstreamJobPattern)
    {
        this(run, maxLines, 0, authentication, collectDownstreamLogs,
                compileDownstreamJobPattern(collectDownstreamLogs, downstreamJobPattern));
    }

    @VisibleForTesting
    PipelineLogExtractor(Run<?, ?> run, int maxLines, int downstreamDepth)
    {
        this(run, maxLines, downstreamDepth, Jenkins.getAuthentication2(), true, Pattern.compile(".*"));
    }

    private PipelineLogExtractor(Run<?, ?> run, int maxLines, int downstreamDepth, Authentication authentication,
                                 boolean collectDownstreamLogs,
                                 Pattern downstreamJobPattern)
    {
        this(run, maxLines, downstreamDepth, authentication, collectDownstreamLogs, downstreamJobPattern,
                new ExtractionStats());
    }

    private PipelineLogExtractor(Run<?, ?> run, int maxLines, int downstreamDepth, Authentication authentication,
                                 boolean collectDownstreamLogs, Pattern downstreamJobPattern,
                                 ExtractionStats stats)
    {
        this.run = run;
        this.maxLines = maxLines;
        this.downstreamDepth = downstreamDepth;
        this.collectDownstreamLogs = collectDownstreamLogs;
        this.downstreamJobPattern = downstreamJobPattern;
        this.authentication = authentication != null ? authentication : Jenkins.getAuthentication2();
        this.stats = stats;
        if (Jenkins.get().getPlugin("pipeline-graph-view") != null) {
            isGraphViewPluginAvailable = true;
        }
    }

    private static Pattern compileDownstreamJobPattern(boolean collectDownstreamLogs, String downstreamJobPattern) {
        if (!collectDownstreamLogs || downstreamJobPattern == null || downstreamJobPattern.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(downstreamJobPattern);
        } catch (PatternSyntaxException e) {
            LOGGER.log(Level.WARNING, "Invalid downstream job pattern \"{0}\". Downstream logs will not be collected.", downstreamJobPattern);
            return null;
        }
    }

    /**
     * Collects error logs from failed downstream (sub-job) builds triggered by this run.
     * <p>
     * Supports two discovery mechanisms:
     * <ol>
     *   <li><b>DownstreamBuildAction</b> (pipeline-build-step plugin): reads the
     *       {@link org.jenkinsci.plugins.workflow.support.steps.build.DownstreamBuildAction}
     *       attached to the current run to find builds triggered by the {@code build} step.</li>
     *   <li><b>Cause.UpstreamCause</b>: scans all jobs in Jenkins for builds whose
     *       {@link Cause.UpstreamCause} points back to this run. This covers cases where
     *       the pipeline-build-step plugin is not installed.</li>
     * </ol>
     * Recursion is bounded by {@link #MAX_DOWNSTREAM_DEPTH} to prevent infinite loops.
     *
     * @param accumulated the list to append downstream log lines into
     * @param visitedRunIds set of already-visited run IDs (job full name + "#" + build number)
     *                      used to prevent duplicate processing across recursive calls
     */
    void collectDownstreamLogs(List<String> accumulated, Set<String> visitedRunIds) {
        boolean foundViaDownstreamBuildAction = false;
        String runId = run.getParent().getFullName() + "#" + run.getNumber();
        if (!collectDownstreamLogs || downstreamJobPattern == null
                || downstreamDepth >= MAX_DOWNSTREAM_DEPTH || !hasRemainingCapacity(accumulated)) {
            return;
        }

        // Strategy A: DownstreamBuildAction (pipeline-build-step plugin)
        if (Jenkins.get().getPlugin("pipeline-build-step") != null) {
            try {
                foundViaDownstreamBuildAction = collectViaDownstreamBuildAction(accumulated, visitedRunIds);
            } catch (Exception e) {
                LOGGER.log(Level.WARNING,
                        "Failed to collect downstream logs via DownstreamBuildAction for " + runId, e);
            }
        }

        if (foundViaDownstreamBuildAction || !hasRemainingCapacity(accumulated)) {
            return;
        }

        // Strategy B: Cause.UpstreamCause — scan builds that list this run as upstream
        try {
            collectViaUpstreamCause(accumulated, visitedRunIds);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING,
                    "Failed to collect downstream logs via UpstreamCause for " + runId, e);
        }
    }

    /**
     * Discovers failed downstream builds via
     * {@link org.jenkinsci.plugins.workflow.support.steps.build.DownstreamBuildAction}
     * and appends their logs to {@code accumulated}.
     */
    private boolean collectViaDownstreamBuildAction(List<String> accumulated, Set<String> visitedRunIds) throws IOException {
        org.jenkinsci.plugins.workflow.support.steps.build.DownstreamBuildAction action =
                run.getAction(org.jenkinsci.plugins.workflow.support.steps.build.DownstreamBuildAction.class);
        if (action == null) {
            return false;
        }
        boolean foundMatchingDownstream = false;
        for (org.jenkinsci.plugins.workflow.support.steps.build.DownstreamBuildAction.DownstreamBuild db : action.getDownstreamBuilds()) {
            if (!hasRemainingCapacity(accumulated)) {
                return foundMatchingDownstream;
            }
            String jobFullName = db.getJobFullName();
            if (!matchesDownstreamJob(jobFullName)) {
                continue;
            }
            Run<?, ?> downstreamRun;
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                downstreamRun = db.getBuild();
            }
            if (downstreamRun == null) {
                continue;
            }
            foundMatchingDownstream = true;
            appendDownstreamRunLog(downstreamRun, accumulated, visitedRunIds);
        }
        return foundMatchingDownstream;
    }

    /**
     * Discovers failed downstream builds by scanning all jobs for builds whose
     * {@link Cause.UpstreamCause} points to this run, and appends their logs to
     * {@code accumulated}.
     */
    private void collectViaUpstreamCause(List<String> accumulated, Set<String> visitedRunIds) throws IOException {
        String thisJobName = run.getParent().getFullName();
        int thisBuildNumber = run.getNumber();
        long thisBuildStartTime = run.getTimeInMillis();

        try (ACLContext ignored = ACL.as2(authentication)) {
            for (hudson.model.Job<?, ?> job : Jenkins.get().getAllItems(hudson.model.Job.class)) {
                if (!hasRemainingCapacity(accumulated)) {
                    return;
                }
                if (!job.hasPermission(Item.READ) || !matchesDownstreamJob(job.getFullName())) {
                    continue;
                }
                // Skip the current job itself
                if (job.getFullName().equals(thisJobName)) {
                    continue;
                }
                Run<?, ?> lastBuild = job.getLastBuild();
                if (lastBuild == null) {
                    continue;
                }
                int scannedCandidates = 0;
                // Walk recent builds of this job to find ones triggered by our run
                for (Run<?, ?> candidate = lastBuild; candidate != null; candidate = candidate.getPreviousBuild()) {
                    if (!hasRemainingCapacity(accumulated) || scannedCandidates >= MAX_UPSTREAM_CAUSE_CANDIDATES_PER_JOB) {
                        break;
                    }
                    scannedCandidates++;
                    // Only look at builds that could have been triggered by our run
                    if (candidate.getTimeInMillis() < thisBuildStartTime) {
                        break;
                    }
                    for (Cause cause : candidate.getCauses()) {
                        if (cause instanceof Cause.UpstreamCause) {
                            Cause.UpstreamCause upstreamCause = (Cause.UpstreamCause) cause;
                            if (upstreamCause.getUpstreamProject().equals(thisJobName)
                                    && upstreamCause.getUpstreamBuild() == thisBuildNumber) {
                                appendDownstreamRunLog(candidate, accumulated, visitedRunIds);
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Returns {@code true} if the given run was aborted because a sibling branch triggered
     * a fail-fast interruption (e.g. via {@code parallelsAlwaysFailFast()} or
     * {@code parallel(failFast: true, ...)}).
     * <p>
     * Jenkins records the interruption cause in an {@link InterruptedBuildAction} attached to
     * the run. When the cause is a fail-fast signal, its
     * {@link CauseOfInterruption#getShortDescription()} contains the phrase "fail fast"
     * (case-insensitive). This distinguishes a sibling-aborted run from a run that was
     * independently aborted by a user or another mechanism.
     *
     * @param run the build to inspect
     * @return {@code true} if the build was interrupted by a fail-fast signal
     */
    boolean isAbortedByFailFast(Run<?, ?> run) {
        if (run.getResult() != Result.ABORTED) {
            return false;
        }
        for (InterruptedBuildAction action : run.getActions(InterruptedBuildAction.class)) {
            for (CauseOfInterruption cause : action.getCauses()) {
                String desc = cause.getShortDescription();
                if (desc != null && desc.toLowerCase(java.util.Locale.ROOT).contains("fail fast")) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasRemainingCapacity(List<String> accumulated) {
        return accumulated.size() < maxLines;
    }

    private boolean matchesDownstreamJob(String jobFullName) {
        return downstreamJobPattern != null && downstreamJobPattern.matcher(jobFullName).matches();
    }

    /**
     * Appends the error content of a single downstream run to {@code accumulated},
     * then recurses into its own downstream builds.
     * <p>
     * <b>Fast path — reuse existing AI explanation:</b> if the downstream run already has an
     * {@link ErrorExplanationAction} (i.e. the sub-job called {@code explainError()} itself),
     * its pre-computed explanation text is used directly. This avoids a redundant AI call and
     * preserves the full context that was available when the sub-job ran.
     * <p>
     * <b>Slow path — extract raw logs:</b> when no {@link ErrorExplanationAction} is present,
     * a {@link PipelineLogExtractor} is created for the downstream run and its log lines are
     * appended as before.
     * <p>
     * Builds that were aborted by a fail-fast signal from a sibling branch are labelled
     * {@code ABORTED (interrupted by fail-fast, not the root cause)} in the section header
     * so that the AI can distinguish them from the build that actually caused the failure.
     *
     * @param downstreamRun  the downstream build to extract content from
     * @param accumulated    the list to append content lines into
     * @param visitedRunIds  set of already-visited run IDs to prevent duplicates
     */
    private void appendDownstreamRunLog(Run<?, ?> downstreamRun, List<String> accumulated,
                                        Set<String> visitedRunIds) throws IOException {
        Result downstreamResult = downstreamRun.getResult();
        if (downstreamResult == null || !downstreamResult.isWorseThan(Result.SUCCESS)) {
            return;
        }
        String jobFullName = downstreamRun.getParent().getFullName();
        int buildNumber = downstreamRun.getNumber();
        String runId = jobFullName + "#" + buildNumber;
        if (!visitedRunIds.add(runId)) {
            return; // already processed
        }
        int remaining = this.maxLines - accumulated.size();
        if (remaining <= 0) {
            return;
        }
        stats.downstreamMatchedCount++;
        if (!canReadDownstreamRun(downstreamRun)) {
            stats.downstreamPermissionSkippedCount++;
            appendHiddenDownstreamPlaceholder(accumulated);
            return;
        }

        boolean failFastAborted = isAbortedByFailFast(downstreamRun);
        String resultLabel = failFastAborted
            ? "ABORTED (interrupted by fail-fast, not the root cause)"
            : String.valueOf(downstreamResult);

        List<String> header = Arrays.asList(
            "### Downstream Job: " + jobFullName + " #" + buildNumber + " ###",
            "Result: " + resultLabel,
            "--- LOG CONTENT ---"
        );

        String runUrl = run.getUrl();

        // Fast path: sub-job already has an AI explanation — reuse it directly.
        ErrorExplanationAction existingExplanation = downstreamRun.getAction(ErrorExplanationAction.class);
        if (existingExplanation != null && existingExplanation.hasValidExplanation()) {
            stats.downstreamReusedExplanationCount++;
            // Redirect "View failure output" to the sub-job's own explanation URL when available.
            if (!failFastAborted && existingExplanation.getUrlString() != null && this.url != null
                    && runUrl != null && this.url.contains(runUrl)) {
                this.url = existingExplanation.getUrlString();
            }
            accumulated.addAll(header);
            accumulated.add("[AI explanation from sub-job]");
            accumulated.addAll(Arrays.asList(existingExplanation.getExplanation().split("\n", -1)));
            accumulated.add("### END OF DOWNSTREAM JOB: " + jobFullName + " ###");
            // No need to recurse further — the sub-job's explanation already covers its own
            // downstream failures (it was produced with full context at the time of the failure).
            return;
        }

        // Slow path: no existing explanation — extract raw logs as before.
        PipelineLogExtractor subExtractor = new PipelineLogExtractor(downstreamRun, remaining, downstreamDepth + 1,
                authentication, collectDownstreamLogs, downstreamJobPattern, stats);
        ExtractionResult subResult = subExtractor.extractFailedStepLog(false);
        List<String> subLog = subResult.logLines();
        if (subLog.isEmpty()) {
            return;
        }

        // If this sub-job genuinely failed (not just aborted by fail-fast) and the parent
        // URL still points to the parent job (i.e. no prior real sub-job failure has already
        // claimed the URL), redirect "View failure output" to the sub-job's failing node.
        if (!failFastAborted && subResult.url() != null && this.url != null
                && runUrl != null && this.url.contains(runUrl)) {
            this.url = subResult.url();
        }

        int remainingCapacity = maxLines - accumulated.size();
        if (remainingCapacity <= 0) {
            // No room left for this downstream section
            return;
        }

        // Append header, truncated if needed
        if (header.size() > remainingCapacity) {
            accumulated.addAll(header.subList(0, remainingCapacity));
            // No room left for sub-log or footer
            return;
        } else {
            accumulated.addAll(header);
            remainingCapacity -= header.size();
        }
        // Reserve at least one line for footer if possible
        final String endMarker = "### END OF DOWNSTREAM JOB: " + jobFullName + " ###";
        if (remainingCapacity <= 0) {
            // No space for sub-log or footer
            return;
        }
        int spaceForSubLog = remainingCapacity - 1; // keep one line for footer
        if (spaceForSubLog > 0) {
            if (subLog.size() > spaceForSubLog) {
                accumulated.addAll(subLog.subList(0, spaceForSubLog));
            } else {
                accumulated.addAll(subLog);
            }
            remainingCapacity = maxLines - accumulated.size();
        }
        // Append footer if there is still room
        if (remainingCapacity > 0) {
            accumulated.add(endMarker);
        }
        // Recurse into sub-job's own downstream builds only if capacity remains
        if (maxLines - accumulated.size() > 0) {
            subExtractor.collectDownstreamLogs(accumulated, visitedRunIds);
        }
    }

    private boolean canReadDownstreamRun(Run<?, ?> downstreamRun) {
        try (ACLContext ignored = ACL.as2(authentication)) {
            return downstreamRun.getParent().hasPermission(Item.READ);
        }
    }

    private void appendHiddenDownstreamPlaceholder(List<String> accumulated) {
        int remainingCapacity = maxLines - accumulated.size();
        if (remainingCapacity <= 0) {
            return;
        }
        List<String> placeholderLines = Arrays.asList(
                "### Downstream Job: [hidden] ###",
                "Result: UNAVAILABLE",
                "Downstream failure details omitted due to permissions.",
                "### END OF DOWNSTREAM JOB: [hidden] ###"
        );
        if (placeholderLines.size() <= remainingCapacity) {
            accumulated.addAll(placeholderLines);
        } else {
            accumulated.addAll(placeholderLines.subList(0, remainingCapacity));
        }
    }
}
