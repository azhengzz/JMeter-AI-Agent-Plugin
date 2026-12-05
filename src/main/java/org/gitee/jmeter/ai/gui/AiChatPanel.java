package org.gitee.jmeter.ai.gui;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.beans.PropertyChangeEvent;
import java.net.URI;
import java.beans.PropertyChangeListener;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.gitee.jmeter.ai.intellisense.InputBoxIntellisense;
import org.gitee.jmeter.ai.intellisense.InstanceMentionProvider;
import org.gitee.jmeter.ai.ipc.InstanceRegistry.InstanceInfo;
import org.gitee.jmeter.ai.agent.AgentLoop;
import org.gitee.jmeter.ai.agent.AgentLoopFactory;
import org.gitee.jmeter.ai.agent.model.AgentResponse;
import org.gitee.jmeter.ai.agent.model.ProgressUpdate;
import org.gitee.jmeter.ai.agent.model.ToolEvent;
import org.gitee.jmeter.ai.agent.presenter.CancelCause;
import org.gitee.jmeter.ai.agent.presenter.TurnEvent;
import org.gitee.jmeter.ai.agent.presenter.TurnHandle;
import org.gitee.jmeter.ai.agent.presenter.TurnOrigin;
import org.gitee.jmeter.ai.agent.presenter.TurnSubscriber;
import org.gitee.jmeter.ai.agent.session.GoalState;
import org.gitee.jmeter.ai.agent.session.GoalStateEvents;
import org.gitee.jmeter.ai.agent.session.Session;
import org.gitee.jmeter.ai.gui.render.UiThemeUtil;
import org.gitee.jmeter.ai.gui.theme.SlimComboBoxUI;
import org.gitee.jmeter.ai.gui.theme.SlimScrollBarUI;
import org.gitee.jmeter.ai.gui.theme.ThemeColors;
import org.gitee.jmeter.ai.gui.theme.ToggleSwitchIcon;
import org.gitee.jmeter.ai.gui.theme.UiTokens;
import org.gitee.jmeter.ai.instance.InstanceContext;
import org.gitee.jmeter.ai.selection.SelectionListener;
import org.gitee.jmeter.ai.selection.SelectionSnapshot;
import org.gitee.jmeter.ai.selection.SelectionTracker;
import org.gitee.jmeter.ai.service.AiService;
import org.gitee.jmeter.ai.service.ClaudeService;

import org.apache.jorphan.gui.JMeterUIDefaults;

import org.gitee.jmeter.ai.utils.AiConfig;
import org.gitee.jmeter.ai.utils.TextUtils;
import org.gitee.jmeter.ai.utils.VersionUtils;
import org.gitee.jmeter.ai.service.provider.ProviderRegistry;
import org.gitee.jmeter.ai.service.provider.AiServiceFactory;
import org.gitee.jmeter.ai.tracing.TracedAiService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Panel for interacting with AI to generate and modify JMeter test plans.
 * Now uses AgentLoop for full agent capabilities (tools, memory, skills).
 */
public class AiChatPanel extends JPanel
        implements PropertyChangeListener, TurnSubscriber {
    private static final Logger log = LoggerFactory.getLogger(AiChatPanel.class);
    private static final String REPO_URL = "https://github.com/azhengzz/JMeter-AI-Agent-Plugin";
    // Guidance ghost painted into the message field while its document is empty.
    private static final String INPUT_PLACEHOLDER = "Type a message. Enter to send, Shift + Enter for a new line";

    /**
     * 当前面板实例(单实例,由 {@link AiMenuItem} 懒创建)。供关闭整合在深度提炼成功后
     * 清空消息区使用——面板未创建时为 null(此时 agentLoop 也未初始化,提炼链路不会走到清空)。
     */
    private static volatile AiChatPanel INSTANCE;

    // UI components (kept for backward compatibility)
    // Component-per-message transcript view (replaces the single-JTextPane HTML
    // document model; the smart-scroll protocol is applied internally per insert).
    private TranscriptView transcript;
    // Wraps transcript; held as a field so the smart-scroll helpers can read/set the vertical
    // scrollbar (auto-scroll-to-bottom while the user is pinned to the tail).
    private JScrollPane chatScrollPane;
    private JTextArea messageField;
    // @-instance mention provider: shared by input intellisense (popup) and send-time parsing.
    private InstanceMentionProvider instanceMentionProvider;
    private JButton sendButton;
    private JComboBox<String> modelSelector;
    // 上下文窗口用量环形指示器（模型选择器右侧；repaint-only 更新，EDT only）
    private ContextUsageRing contextRing;
    // Agent components
    private AgentLoop agentLoop;
    private ClaudeService claudeService; // Keep for model loading
    private AiService currentAiService; // Track current service

    // Store the base font sizes for scaling
    private float baseChatFontSize;
    private float baseMessageFontSize;

    // 渐进展示过工具调用的回合 id 集合（per-turn）：并行活回合交叠（换血后退役 loop
    // 的回合与当前 loop 的回合）时按回合身份归属「是否已渐进显示」，兄弟回合的进度
    // 不得吞掉本回合的工具摘要、也不得使已渐进显示过的回合重复补显
    private final Set<Long> progressiveToolCallTurnIds = new HashSet<>();
    // Separate Stop button (visible during agent processing)
    private JButton stopButton;
    private JButton recButton;
    /** 录制编排（按钮态/参数窗/产物落点/延后导入），面板只持有按钮用于布局。 */
    private RecorderController recorder;

    /**
     * 会话渲染代数：/new、"+"、关闭整合清空时 +1（统一经 {@link #advanceRenderEpoch}）。
     * {@link #onTurnEvent} 通知时捕获当前值，EDT 上经 {@link #dispatch} 比对——不符即
     * 旧会话的迟到渲染，丢弃。关两类窗口：重置恰逢回合完成（signalCancel 对已完成
     * future no-op）时排在其后的结论投递；工具批在跑（join 不响应 interrupt）时
     * 重置后落地的 TOOL_CALL 进度。都在 EDT 上读写，volatile 仅兜底。
     */
    private volatile int conversationGeneration;

    /**
     * 活回合 id 集合（{@link TurnHandle#id()}，进程级单调）：{@code dispatch} 的
     * PROGRESS/终态过滤依据——id 不在集合内的投递即武装前早到或 {@code /new} 后迟到，
     * 丢弃。TURN_STARTED 分支与 {@link #adoptRunningIpcTurnIfNeeded} 领养写入，任一
     * 终态（TURN_COMPLETED/TURN_CANCELLED）移除。只在 EDT 读写。
     */
    private final Set<Long> liveTurnIds = new HashSet<>();

    /**
     * loading 指示武装位：{@link #armActiveTurn} 置位，{@link #removeLoadingIndicator}
     * 移除转录尾部的思考行组件后清零——未武装时直接跳过（指示必不在转录里）。
     * 与 liveTurnIds 同一批 EDT 读写（arm/remove 调用点全在事件派发路径上）。
     */
    private boolean loadingIndicatorArmed;

    // Selection context bar (current JMeter element + focused control)
    private SelectionContextBar selectionContextBar;
    private JCheckBox injectContextCheckBox;
    private SelectionListener selectionTrackerListener;

    // Goal 状态三件套（goal-status-ui）：输入卡内状态条（含 ⏸/▶/展开）+ 输入卡呼吸
    // 光晕。goal 状态经 GoalStateEvents（GoalState.store 咽喉点广播）驱动，不经回合
    // 事件流。goalStateListener 持字段引用——方法引用每次 this::x 生成新对象，
    // cleanup 摘除必须按同一实例。
    private GoalStrip goalStrip;
    private GoalGlowAnimator goalGlow;
    /** 输入卡圆角壳：光晕带以它的矩形为锚画进面板既有静区（见 {@link GoalGlowPainter}）。 */
    private RoundedBorderPanel inputCard;
    /**
     * 上一次<b>绘制</b>过的卡片矩形（面板坐标，仅 paintComponent 读写的 EDT 私有态）：
     * 布局变化的自动脏区域只盖住组件自身界内，光晕带落在组件界外的旧环像素（页边距
     * 与输入坞上方空隙）不会被任何自动重绘覆盖。绘制时发现矩形已变 → 对旧带补一次
     * repaint 清残留（展开/收起/终态收起后转录区两侧的竖向光晕残影）。不挂
     * ComponentListener——组件事件异步投递，到达时矩形早已易主，时序上不可靠。
     */
    private Rectangle lastPaintedGlowCardRect;
    private final GoalStateEvents.Listener goalStateListener = this::onGoalStateChanged;
    /**
     * 最近一份 goal 快照（volatile）：构造早期（订阅先于 UI 字段就位）到达的快照
     * 暂存于此，由构造末尾的 {@link #flushGoalStrip}（EDT）重放——hydrate 与实时
     * 事件在「面板半构造」窗口内都不丢。
     */
    private volatile GoalState.GoalSnapshot lastGoalSnapshot;

    /**
     * IME 组合态标志（volatile：InputMethod 事件与按键事件可能在 EDT 之外交错）：
     * 输入法组合进行中为 true——Enter 键按下时若组合未提交，Enter 只结束组合不发送。
     */
    private volatile boolean imeComposing;

    /**
     * Constructs a new AiChatPanel.
     */
    public AiChatPanel() {
        INSTANCE = this; // 单实例注册,供关闭整合提炼成功后清空消息区
        // Initialize services (keep for model loading)
        claudeService = new ClaudeService();

        // 回合事件订阅挂工厂级表（早于首个 getAgentLoop——见 AgentLoopFactory 注释）：
        // 模型切换换血 loop 后订阅不丢，懒创建面板对在跑回合的后续事件照常可达
        AgentLoopFactory.addTurnSubscriber(this);

        // goal 状态订阅（先订阅后 hydrate——此后变更不丢）：回调线程不保证（工具池
        // 线程/loop 线程/EDT/可能在 resetFenceLock 内），onGoalStateChanged 恰一次
        // invokeLater 编组（契约见 GoalStateEvents.Listener）
        GoalStateEvents.addListener(goalStateListener);

        // Initialize AgentLoop with ClaudeService as the default AI service
        initializeAgentLoop();
        // 面板懒创建：委派/CLI 回合可能先于面板存在——构造完成时领养在跑回合
        //（invokeLater 排队，等 UI 字段全部就绪后执行，见方法注释）
        adoptRunningIpcTurnIfNeeded();

        // goal 状态恢复：进程内缓存优先，否则从 session 持久化读（覆盖 JMeter 重启
        // 后磁盘仍有 ACTIVE/PAUSED goal 的场景）；初始呈现只认 ACTIVE/BLOCKED/PAUSED
        // ——终态历史不回放（recap 已按既有契约渲染在聊天流）
        hydrateGoalState();

        // Register for UI refresh events (for zoom functionality)
        UIManager.addPropertyChangeListener(this);

        // Set up the panel layout
        setLayout(new BorderLayout());
        setPreferredSize(new Dimension(500, 600));
        setMinimumSize(new Dimension(350, 400));
        setBorder(BorderFactory.createEmptyBorder(0,
                UiTokens.PAGE_MARGIN, UiTokens.PAGE_MARGIN, UiTokens.PAGE_MARGIN));

        // Initialize model selector with loading state. The anonymous subclass
        // re-pins the self-drawn UI from inside updateUI: the host
        // look-and-feel/zoom refresh sweeps all windows with
        // updateComponentTreeUI, which swaps the combo back to the native
        // delegate, and the "lookAndFeel" event fires before that sweep —
        // so the slim field can only survive by repairing itself here.
        modelSelector = new JComboBox<String>() {
            @Override
            public void updateUI() {
                super.updateUI();
                setUI(new SlimComboBoxUI());
                setFont(UiTokens.caption(UIManager.getFont("ComboBox.font")));
            }

            @Override
            public void setBounds(int x, int y, int width, int height) {
                // BorderLayout.CENTER stretches the field to the controls
                // row's full height (the buttons' 32px); keep the slim field's
                // own preferred height and center it in the span instead, so
                // the selector reads lighter than the actions beside it.
                int slim = getPreferredSize().height;
                if (height > slim) {
                    y += (height - slim) / 2;
                    height = slim;
                }
                super.setBounds(x, y, width, height);
            }
        };
        modelSelector.addItem(null); // Add empty item while loading
        modelSelector.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected,
                    boolean cellHasFocus) {
                if (value == null) {
                    value = "Loading models...";
                }
                Component component = super.getListCellRendererComponent(list, value, index, isSelected,
                        cellHasFocus);
                if (index == -1) {
                    // Closed combo field (index -1): card background with
                    // ordinary body text — the selected model is a reading
                    // value, not a highlighted link; popup rows keep the host
                    // LaF's list styling.
                    component.setBackground(ThemeColors.elevatedSurface());
                    component.setForeground(ThemeColors.foreground());
                }
                return component;
            }
        });

        // Context window usage ring: lives right of the model selector, refreshed by
        // USAGE progress updates after every LLM call (see handleProgressNow).
        contextRing = new ContextUsageRing();

        // Load models in background
        loadModelsInBackground();

        // Add a listener to handle model changes
        modelSelector.addActionListener(e -> {
            String selectedModel = (String) modelSelector.getSelectedItem();
            if (selectedModel != null) {
                log.info("Model selected from dropdown: {}", selectedModel);

                // Parse the model ID to extract provider and model name
                // Format: "provider:model" or just "model"
                String modelName = selectedModel;
                if (selectedModel.contains(":")) {
                    String[] parts = selectedModel.split(":", 2);
                    String provider = parts[0];
                    modelName = parts[1];

                    // Set the model in the appropriate service
                    switch (provider) {
                        case "openai", "deepseek", "zhipu", "moonshot", "minimax", "langcat", "ollama" -> {
                            log.info("Using {} provider for model: {}", provider, modelName);
                        }
                        default -> {
                            // Anthropic (provider tag "anthropic:"): needs the bare model id.
                            claudeService.setModel(modelName);
                            log.info("Using Anthropic provider for model: {}", modelName);
                        }
                    }
                } else {
                    // No provider prefix, assume Anthropic
                    claudeService.setModel(selectedModel);
                    log.info("Using Anthropic provider for model: {}", selectedModel);
                }

                // Switch the AI service based on the selected model
                switchAiService();
            }
        });

        // Create a panel for the chat area with header. Non-opaque: the
        // rounded canvas shell wrapped around it (see the dock assembly at
        // the bottom) paints the display area's background.
        JPanel chatPanel = new JPanel(new BorderLayout());
        chatPanel.setOpaque(false);

        // Create a header panel for the title and new chat button
        JPanel headerPanel = createHeaderPanel();
        chatPanel.add(headerPanel, BorderLayout.NORTH);

        // Initialize the transcript (component-per-message chat view)
        // Use configured font size if set, otherwise use system default font size
        Font defaultFont = UIManager.getFont("TextField.font");
        int configuredFontSize = AiConfig.getChatFontSize();
        int fontSize = configuredFontSize > 0 ? configuredFontSize : defaultFont.getSize();
        Font largerFont = new Font(defaultFont.getFamily(), defaultFont.getStyle(), fontSize);
        largerFont = UiThemeUtil.ensureCjkSupport(largerFont);
        transcript = new TranscriptView(largerFont);
        // Store the base font size for scaling
        baseChatFontSize = largerFont.getSize2D();

        // Add keyboard shortcut for undo (Cmd+Z on Mac, Ctrl+Z on Windows/Linux)
        InputMap inputMap = transcript.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        ActionMap actionMap = transcript.getActionMap();

        // Define the key stroke based on the platform - using modern API instead of
        // deprecated Event.META_MASK
        KeyStroke undoKeyStroke;
        KeyStroke redoKeyStroke;
        String osName = System.getProperty("os.name").toLowerCase();
        if (osName.contains("mac")) {
            // Mac (Cmd+Z for undo, Cmd+Shift+Z for redo)
            undoKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.META_DOWN_MASK);
            redoKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_Z,
                    InputEvent.META_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK);
        } else if (osName.contains("linux")) {
            // Linux (Ctrl+Z for undo, Ctrl+Shift+Z for redo)
            undoKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK);
            redoKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_Z,
                    InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK);
        } else {
            // Windows (Ctrl+Z for undo, Ctrl+Shift+Z for redo)
            undoKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK);
            redoKeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_Z,
                    InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK);
        }

        inputMap.put(undoKeyStroke, "undoAction");
        actionMap.put("undoAction", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                // Undo/Redo functionality is now handled by AgentLoop tools
                // Use the agent's undo capability or type @undo in the chat
                transcript.addSystemMessage(
                        "Undo is available through AgentLoop. Type 'undo' in the chat or use the appropriate tool.",
                        org.gitee.jmeter.ai.gui.theme.ThemeColors.info());
            }
        });

        // Add keyboard shortcut for redo
        inputMap.put(redoKeyStroke, "redoAction");
        actionMap.put("redoAction", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                // Undo/Redo functionality is now handled by AgentLoop tools
                // Use the agent's redo capability or type @redo in the chat
                transcript.addSystemMessage(
                        "Redo is available through AgentLoop. Type 'redo' in the chat or use the appropriate tool.",
                        org.gitee.jmeter.ai.gui.theme.ThemeColors.info());
            }
        });

        // The slim overlay scrollbar keeps the transcript in the card design
        // language — a host-LaF track would sit flush against the display
        // card's edge now that the scroll column carries no side padding. The
        // scroller factory re-pins the bar across LaF sweeps and leaves the
        // wheel handler alone.
        chatScrollPane = SlimScrollBarUI.scroller(transcript,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        // The card stream and the input card both visually land 7px in, but
        // by independent routes: the stream column at page margin 6 + the
        // display card's 1px content inset, the input card at page margin 6
        // + its outline stroke. Touching either shifts one column only —
        // keep the two +1s in step. A little space above keeps the first
        // card clear of the header rule.
        chatScrollPane.setBorder(BorderFactory.createEmptyBorder(UiTokens.SPACE_1, 0, 0, 0));
        chatPanel.add(chatScrollPane, BorderLayout.CENTER);

        // Apply theme-aware canvas color. Also re-applied on Look and Feel change
        // (see propertyChange); card colors are re-derived by TranscriptView.refreshTheme.
        refreshChatColors();

        // The bottom dock is one fixed-height input card: a rounded
        // RoundedBorderPanel stacks the context row (top), the message field
        // (middle) and the controls row (bottom) inside a single composer —
        // the transcript above takes every remaining pixel, there is no
        // resizable divider. The panel itself stays transparent so the card's
        // rounded elevated fill shows through; only a slim gap above separates
        // the card from the transcript, the panel's page margin already pads
        // the other edges (the card fills the dock nearly edge to edge).
        JPanel bottomPanel = new JPanel(new BorderLayout());
        bottomPanel.setOpaque(false);
        bottomPanel.setBorder(BorderFactory.createEmptyBorder(
                UiTokens.SPACE_2, 0, 0, 0));

        // Context row: contextRow uses BorderLayout: CENTER holds the selection
        // context bar so it stretches to (nearly) full row width, EAST holds the
        // inject-context checkbox at the right edge.
        JPanel contextRow = new JPanel(new BorderLayout(8, 0));
        contextRow.setOpaque(false);

        // Selection context bar: shows current JMeter element + focused control
        selectionContextBar = new SelectionContextBar();
        contextRow.add(selectionContextBar, BorderLayout.CENTER);

        // Toggle: whether to inject current selection into UserMessage sent to LLM
        injectContextCheckBox = new JCheckBox("ToAI", SelectionTracker.isInjectToContextEnabled());
        injectContextCheckBox.setToolTipText("When checked, each message automatically appends the currently selected JMeter element info (type/name/id/focused field) to the context so the AI is aware of it.");
        injectContextCheckBox.setMargin(new Insets(0, 4, 0, 0));
        // Self-drawn toggle switch (pill track + round knob) instead of the
        // host LaF's native checkbox glyph: the track takes the accent tone
        // when on and a quiet gray when off (dark themes deepen the off track
        // and lift the knob to white, where the quiet tones converge). Icons
        // read ThemeColors at paint time, so they follow theme without
        // re-wiring.
        injectContextCheckBox.setOpaque(false);
        injectContextCheckBox.setFocusPainted(false);
        injectContextCheckBox.setIcon(ToggleSwitchIcon.off());
        injectContextCheckBox.setSelectedIcon(ToggleSwitchIcon.on());
        injectContextCheckBox.setIconTextGap(4);
        injectContextCheckBox.addItemListener(e ->
                SelectionTracker.setInjectToContextEnabled(e.getStateChange() == ItemEvent.SELECTED));
        contextRow.add(injectContextCheckBox, BorderLayout.EAST);
        // contextRow is wired into the unified input card below, once the
        // controls row exists too.

        // Initialize message field. The anonymous subclass paints a guidance
        // ghost while the document is empty; visibility is purely
        // document-length driven, so it disappears on the first typed or
        // composed character and returns after a clear without any extra
        // state or listeners.
        // Five visible rows: a multi-line draft stays readable without the
        // field growing into the transcript (the card keeps its preferred
        // stack height — rows ARE the dock's height budget for the middle).
        messageField = new JTextArea(5, 20) {
            @Override
            protected void paintComponent(Graphics graphics) {
                // The ghost goes down FIRST: the text UI paints highlights,
                // text and finally the caret, so painting the placeholder
                // beforehand keeps the caret (and typed text) above it — the
                // native placeholder look instead of the caret notched behind
                // the first glyph. Safe because the field is non-opaque, so
                // the text UI skips its background fill and cannot erase the
                // ghost here.
                if (getDocument().getLength() == 0) {
                    Graphics2D ghost = (Graphics2D) graphics.create();
                    try {
                        Insets insets = getInsets();
                        ghost.setColor(ThemeColors.secondaryText());
                        ghost.drawString(INPUT_PLACEHOLDER, insets.left,
                                insets.top + getFontMetrics(getFont()).getAscent());
                    } finally {
                        ghost.dispose();
                    }
                }
                super.paintComponent(graphics);
            }
        };
        messageField.setLineWrap(true);
        messageField.setWrapStyleWord(true);
        messageField.setFont(largerFont);

        // Store the base font size for scaling
        baseMessageFontSize = largerFont.getSize2D();
        messageField.setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));
        messageField.setOpaque(false);

        // Setup intellisense for command suggestions and @-instance mentions
        instanceMentionProvider = new InstanceMentionProvider();
        new InputBoxIntellisense(messageField, instanceMentionProvider);

        // IME 组合态防护：中文拼音等输入法「选字确认」的第一次 Enter 不得被当作
        // 发送。组合进行中（已上屏字符 < 组合文本长度）时置位，提交/取消时复位。
        messageField.enableInputMethods(true);
        messageField.addInputMethodListener(new InputMethodListener() {
            @Override
            public void inputMethodTextChanged(InputMethodEvent e) {
                int committed = e.getCommittedCharacterCount();
                int composedLength = e.getText() == null ? 0
                        : e.getText().getEndIndex() - e.getText().getBeginIndex();
                imeComposing = composedLength - committed > 0;
            }

            @Override
            public void caretPositionChanged(InputMethodEvent e) {
                // no-op
            }
        });

        // Add key listener for Enter to send message, Shift+Enter for newline
        messageField.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                // intellisense 监听器先注册：弹窗可见时消费 Enter/Tab 以接受候选。
                // AWT 仍会把已消费的事件投递给同组件的后续 listener，故此处必须
                // 尊重消费标记——否则"Enter 选中候选"会连带着把消息直接发出。
                if (e.isConsumed()) {
                    return;
                }
                if (e.getKeyCode() == KeyEvent.VK_ENTER) {
                    e.consume();
                    if (e.isShiftDown()) {
                        messageField.insert("\n", messageField.getCaretPosition());
                    } else if (!imeComposing) {
                        // IME 组合中的确认 Enter 只结束组合，不发送
                        sendMessage();
                    }
                }
            }
        });

        // Input box spans the full width of the input card's middle row; the
        // scrollbar uses the chat design system's slim overlay bar (the host
        // LaF's arrow scrollbar clashes with the card). The factory bars
        // re-pin themselves across LaF/zoom refreshes, and the pane's wheel
        // gesture stays untouched so a long draft still scrolls under the
        // pointer.
        JScrollPane messageScrollPane = SlimScrollBarUI.scroller(messageField,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        messageScrollPane.setBorder(BorderFactory.createEmptyBorder());
        messageScrollPane.setOpaque(false);
        messageScrollPane.getViewport().setOpaque(false);

        // Initialize send button
        sendButton = new QuietButton("Send", QuietButton.Kind.PRIMARY);
        sendButton.addActionListener(e -> sendMessage());

        // Initialize stop button (hidden by default, shown during agent processing)
        stopButton = new StopButton(this::stopActiveTask);
        stopButton.setVisible(false);

        // Recording button (browser-recording): the controller direct-drives the
        // RecorderEngine state machine, bypassing the turn event stream. The
        // process-level single session lives in RecorderRuntime and survives
        // panel re-creation (controller hydrates the button from real state).
        recorder = new RecorderController(new RecorderController.Host() {
            @Override
            public void appendSystemMessage(String text, java.awt.Color color) {
                transcript.addSystemMessage(text, color);
            }

            @Override
            public java.awt.Window window() {
                return SwingUtilities.getWindowAncestor(AiChatPanel.this);
            }

            @Override
            public boolean turnActive() {
                return agentLoop != null && agentLoop.hasActiveRun(InstanceContext.currentSessionKey());
            }

            @Override
            public int generation() {
                return conversationGeneration;
            }
        });
        recButton = recorder.button();

        // Controls row below the input box: model selector as the flexible
        // middle, Stop + Send right-aligned. BorderLayout
        // hands WEST/EAST their preferred sizes and all remaining width to CENTER,
        // so when the panel narrows the combo shrinks (text clips, arrow stays
        // clickable) instead of painting over the buttons. BorderLayout ignores
        // preferred/maximum sizes on CENTER, so the wrapper caps the combo at
        // half the row width by clipping its own setBounds — the cap only ever
        // shrinks, so the shrink-when-narrow behavior above is unaffected.
        // FlowLayout.RIGHT pins the buttons' right edge, so toggling Stop's
        // visibility (or Send's Send/Insert relabel) only grows the row leftward
        // — Send's position stays stable.
        JPanel controlsRow = new JPanel(new BorderLayout(8, 0));
        controlsRow.setOpaque(false);

        JPanel modelGroup = new JPanel(new BorderLayout(6, 0)) {
            @Override
            public void setBounds(int x, int y, int width, int height) {
                Container parent = getParent();
                if (parent != null) {
                    width = Math.min(width, parent.getWidth() / 2);
                }
                super.setBounds(x, y, width, height);
            }
        };
        modelGroup.setOpaque(false);
        modelGroup.add(modelSelector, BorderLayout.CENTER);
        // 用量环占 EAST（hgap=6 与 combo 留间隔；BorderLayout 给固定 preferred 宽 18px）
        modelGroup.add(contextRing, BorderLayout.EAST);
        controlsRow.add(modelGroup, BorderLayout.CENTER);

        JPanel buttonRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        buttonRow.setOpaque(false);
        buttonRow.add(recButton);
        buttonRow.add(stopButton);
        buttonRow.add(sendButton);
        controlsRow.add(buttonRow, BorderLayout.EAST);

        // Unify the rows into one rounded input card (the reference plugin's
        // unified composer): goal strip slot on top (hidden without a goal —
        // BorderLayout skips invisible children, so the no-goal layout is
        // byte-identical to before), context row next, message field in the
        // middle, model selector + buttons at the bottom. Rows stay
        // non-opaque so the card's rounded elevated fill shows through; the
        // wrapper's padding keeps every row clear of the corners.
        goalStrip = new GoalStrip(new GoalStrip.GoalActions() {
            @Override
            public void onPauseRequested() {
                requestGoalPause();
            }

            @Override
            public void onResumeRequested() {
                requestGoalResume();
            }
        }, GoalStrip.swingTimerFactory(), this::getHeight);
        goalStrip.setVisible(false);

        JPanel inputArea = new JPanel(new BorderLayout(0, UiTokens.SPACE_1));
        inputArea.setOpaque(false);
        inputArea.setBorder(BorderFactory.createEmptyBorder(
                UiTokens.SPACE_1 + 2, UiTokens.SPACE_3, UiTokens.SPACE_2, UiTokens.SPACE_3));
        inputArea.add(contextRow, BorderLayout.NORTH);
        inputArea.add(messageScrollPane, BorderLayout.CENTER);
        inputArea.add(controlsRow, BorderLayout.SOUTH);

        // The card's focus ring follows the message field's focus, so typing
        // lights up the whole composer like the reference plugin's input card.
        RoundedBorderPanel inputBorderPanel = inputCard = new RoundedBorderPanel(inputArea);
        // goal 状态条贴卡片顶（卡壳 NORTH，藏在输入区内边距之外）：全宽色带直接铺到
        // 卡边，圆角外形由 RoundedBorderPanel 的 paintChildren 裁剪统一负责，与卡身
        // 连成一体；无 goal 时 NORTH 隐零高度，布局与无 goal 状态完全一致
        inputCard.add(goalStrip, BorderLayout.NORTH);
        // goal 呼吸光晕（零布局）：光环由面板 paintComponent 画进输入卡外侧的既有
        // 静区（页边距 + 输入坞上方空隙），点亮/熄灭不改任何布局尺寸。ACTIVE 呼吸 /
        // BLOCKED 静态琥珀 / PAUSED 与终态熄灭；面板隐藏时暂停（SHOWING_CHANGED），
        // 恢复可见且 goal 仍活跃时续跑——防 JMeter 会话全程后台空转
        goalGlow = new GoalGlowAnimator(this::repaintGlowBand);
        goalGlow.onModeChange(this::repaintGlowBand);
        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                if (isShowing()) {
                    // 恢复可见时按当前 goal 状态重点火：ACTIVE 呼吸 + BLOCKED 静态
                    // 琥珀环（零动画成本，不受防空转目的约束）——PAUSED/终态保持熄灭
                    goalStrip.setHostShowing(true); // 状态条呼吸表随恢复可见续跑
                    GoalState.Status status = goalStrip.status();
                    if (status == GoalState.Status.ACTIVE) {
                        goalGlow.setGoalActive();
                    } else if (status == GoalState.Status.BLOCKED) {
                        goalGlow.setGoalBlocked();
                    }
                } else {
                    goalStrip.setHostShowing(false); // 状态条呼吸表随隐藏停表（防后台空转）
                    goalGlow.off();
                }
            }
        });
        // 构造末尾冲刷暂存的 goal 快照（hydrate/早期事件可能在 UI 字段就位前到达）
        SwingUtilities.invokeLater(this::flushGoalStrip);
        // 同点水合录制按钮：面板晚于引擎 RECORDING 构造时（IPC/CLI 工具先驱动录制）
        // 按引擎真实状态补齐红停止钮，否则非红「● REC」会一直错到停录
        SwingUtilities.invokeLater(() -> recorder.hydrate());
        messageField.addFocusListener(new java.awt.event.FocusAdapter() {
            @Override
            public void focusGained(java.awt.event.FocusEvent e) {
                inputCard.setFocused(true);
            }

            @Override
            public void focusLost(java.awt.event.FocusEvent e) {
                inputCard.setFocused(false);
            }
        });
        bottomPanel.add(inputCard, BorderLayout.CENTER);

        // Style the control rows with the chat design tokens (first pass; also
        // re-applied on every Look and Feel change via refreshChatColors).
        applyControlBarTheme();

        // The display area (header + transcript) sits in one rounded shell —
        // the same card language as the composer below, canvas-tinted to
        // carry the transcript's original background token unchanged. The
        // 1px content inset keeps the stream clear of the outline stroke.
        RoundedBorderPanel displayCard = new RoundedBorderPanel(chatPanel, true);
        displayCard.setBorder(BorderFactory.createEmptyBorder(1, 1, 1, 1));

        // Fixed-height input dock: the transcript takes every remaining pixel
        // above the input card; the card keeps its preferred stack height at
        // the bottom (BorderLayout SOUTH) with no resizable divider.
        add(displayCard, BorderLayout.CENTER);
        add(bottomPanel, BorderLayout.SOUTH);

        // Display welcome message
        displayWelcomeMessage();

        // Subscribe to selection tracker (L1: tree node, L2: focused control)
        installSelectionTracker();
    }

    /**
     * goal 呼吸光晕画在面板自身的底色之上、任何子组件之前：输入卡随后铺下的圆角
     * 填充与描边盖住环带内侧的重叠，环看起来只从卡片边缘向外长进既有静区（页边距
     * 与输入坞上方空隙）。绘制读 {@link GoalGlowAnimator} 的实时模式/alpha/扫掠角
     * （无状态），动画帧与模式边沿各自触发 {@link #repaintGlowBand}。
     */
    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Rectangle cardRect = glowCardRect();
        // 矩形随布局变化的自愈清理（展开/收起/条显隐都会挪动卡片）：本帧画的是新
        // 位置的环，旧位置的环像素在组件界外、自动脏区域盖不到——对旧带补一次
        // repaint（下一帧执行）。呼吸动画 80ms 一帧保证清理及时到达
        if (lastPaintedGlowCardRect != null && !lastPaintedGlowCardRect.equals(cardRect)) {
            repaint(GoalGlowPainter.bandAround(lastPaintedGlowCardRect));
        }
        lastPaintedGlowCardRect = cardRect;
        GoalGlowPainter.paint(g, goalGlow, cardRect);
    }

    /** 输入卡矩形换算到面板坐标；未布局或已清理时返回 null（paint/repaint 早退）。 */
    private Rectangle glowCardRect() {
        if (inputCard == null || inputCard.getWidth() <= 0 || inputCard.getHeight() <= 0) {
            return null;
        }
        return SwingUtilities.convertRectangle(inputCard.getParent(), inputCard.getBounds(), this);
    }

    /**
     * 光晕带区域重绘：卡片矩形四周外扩余量，动画帧与模式边沿共用同一条路径——
     * 熄灭沿复用同一 repaint 清掉残留像素（卡片矩形取值与光晕模式无关，熄灭沿
     * 也能算出同一条带）。
     */
    private void repaintGlowBand() {
        Rectangle cardRect = glowCardRect();
        if (cardRect != null) {
            repaint(GoalGlowPainter.bandAround(cardRect));
        }
    }

    /**
     * Subscribe to {@link SelectionTracker} so the {@link SelectionContextBar}
     * reflects the current JMeter element selection and editor-panel focus.
     *
     * <p>{@code SelectionTracker.install()} is idempotent: it is normally installed
     * by {@code SelectionInitCommand} on JMeter's ADD_ALL event, but we call it
     * here as a fallback in case the panel is created before that event fires.
     */
    private void installSelectionTracker() {
        SelectionTracker.install();
        selectionTrackerListener = new SelectionListener() {
            @Override
            public void onComponentSelected(SelectionSnapshot snapshot) {
                SwingUtilities.invokeLater(() -> selectionContextBar.update(snapshot));
            }

            @Override
            public void onElementFocused(SelectionSnapshot snapshot) {
                SwingUtilities.invokeLater(() -> selectionContextBar.update(snapshot));
            }
        };
        SelectionTracker.addListener(selectionTrackerListener);
        // Sync current selection state immediately so the bar isn't empty on first open
        SelectionTracker.fireInitialSnapshot(selectionTrackerListener);
    }

    /**
     * Creates the header panel with title and new chat button.
     * 
     * @return The header panel
     */
    private JPanel createHeaderPanel() {
        JPanel headerPanel = new JPanel(new BorderLayout());
        Color headerBorderColor = getThemeColor("Separator.foreground", Color.LIGHT_GRAY);
        // Non-opaque so the display card's rounded canvas fill shows through;
        // the card outline replaces the old top rule and the bottom separator
        // stays on as the header's internal rule.
        headerPanel.setOpaque(false);
        headerPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, headerBorderColor),
                BorderFactory.createEmptyBorder(UiTokens.SPACE_2,
                        UiTokens.PAGE_MARGIN, UiTokens.SPACE_2, UiTokens.PAGE_MARGIN)));

        // Add a title to the left side of the header panel
        JLabel titleLabel = new JLabel("Gitee Ai - JMeter Agent v" + VersionUtils.getVersion());
        titleLabel.setFont(new Font(titleLabel.getFont().getName(), Font.BOLD, 14));

        // Title + Star link grouped on the left so the star sits right of the version.
        JPanel titlePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        titlePanel.setOpaque(false);
        titlePanel.add(titleLabel);
        titlePanel.add(createStarLinkButton());
        headerPanel.add(titlePanel, BorderLayout.WEST);

        // Create the "New Chat" button in the same self-drawn primary language
        // as the Send button (soft accent tint + accent glyph), so it re-themes
        // with the card instead of wearing the LaF's native gradient chrome.
        QuietButton newChatButton = new QuietButton("+", QuietButton.Kind.PRIMARY);
        newChatButton.setToolTipText("Start a new conversation");

        // Add action listener to reset the conversation
        newChatButton.addActionListener(e -> startNewConversation());

        // Add the button to the right side of the header panel
        headerPanel.add(newChatButton, BorderLayout.EAST);

        return headerPanel;
    }

    /**
     * Build the "⭐ Star" hyperlink-style button that opens the project repo.
     * Rendered as an inline link: no border, no fill, blue text, hand cursor.
     */
    private static JButton createStarLinkButton() {
        JButton starButton = new JButton("⭐ Star");
        starButton.setBorderPainted(false);
        starButton.setContentAreaFilled(false);
        starButton.setFocusPainted(false);
        starButton.setOpaque(false);
        starButton.setMargin(new Insets(0, 2, 0, 2));
        starButton.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        starButton.setForeground(new Color(9, 105, 218));
        starButton.setFont(new Font(starButton.getFont().getName(), Font.PLAIN, 13));
        starButton.setToolTipText("Star the project on GitHub");
        starButton.addActionListener(e -> openRepoUrl());
        return starButton;
    }

    private static void openRepoUrl() {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(REPO_URL));
            } else {
                log.warn("Desktop browsing is not supported on this platform");
            }
        } catch (Exception ex) {
            log.error("Failed to open repo URL: {}", REPO_URL, ex);
        }
    }

    /**
     * Loads the available models in the background.
     */
    private void loadModelsInBackground() {
        new SwingWorker<List<String>, Void>() {
            @Override
            protected List<String> doInBackground() {
                String provider = AiConfig.getDefaultProvider();
                String model = AiConfig.getDefaultModel();
                String modelId = provider + ":" + model;
                log.info("Model selector using global config: {}", modelId);
                return List.of(modelId);
            }

            @Override
            protected void done() {
                try {
                    List<String> models = get();
                    modelSelector.removeAllItems();

                    String globalModelId = AiConfig.getDefaultProvider() + ":" + AiConfig.getDefaultModel();

                    for (String model : models) {
                        modelSelector.addItem(model);
                    }

                    if (modelSelector.getItemCount() > 0) {
                        modelSelector.setSelectedIndex(0);
                        String selectedModel = (String) modelSelector.getSelectedItem();
                        updateRawServiceForModel(selectedModel);
                        switchAiService();
                        log.info("Model selector set to: {}", selectedModel);
                    }
                } catch (Exception e) {
                    log.error("Failed to load models", e);
                }
            }
        }.execute();
    }

    /**
     * Initialize the AgentLoop with the appropriate AI service.
     */
    private void initializeAgentLoop() {
        try {
            // Get the default AI service based on current model selection
            // During construction, modelSelector may not be initialized yet
            AiService aiService;
            if (modelSelector == null) {
                // 构造期取默认模型服务：走 AiServiceFactory 缓存（含 LangSmith 包装），
                // 与 IpcServer.resolveAgentLoop 的预热用同一裸 model → 同一缓存实例 →
                // 同一 AgentLoop 单例。面板是懒创建的（用户首次打开才构造），若此处换掉
                // 单例，IPC 正在跑的委派/CLI 回合会被孤儿化：其通知发在旧 loop 上
                // （旧 loop 的 presenter 为 null，全部静默丢失），STOP 经新 loop 恒
                // hasActiveRun=false 无法终止。currentAiService 同指工厂实例：模型加载
                // 完成后 switchAiService 比对 newService != currentAiService 时，选中
                // 默认模型则不重建。
                AiService factoryService = null;
                try {
                    factoryService = AiServiceFactory.createService(AiConfig.getDefaultModel());
                } catch (Exception e) {
                    log.warn("Default model service unavailable, falling back to panel-local ClaudeService", e);
                }
                if (factoryService != null) {
                    aiService = factoryService;
                    currentAiService = factoryService;
                } else {
                    aiService = TracedAiService.wrap(claudeService);
                    currentAiService = claudeService;
                }
            } else {
                aiService = getAiServiceForCurrentModel();
            }

            agentLoop = AgentLoopFactory.getAgentLoop(aiService);

            if (agentLoop == null) {
                log.warn("AgentLoop is disabled or failed to initialize. Some features may not work.");
            } else {
                // IPC 回合（委派/CLI）与 re-publish 孤儿回合的呈现均走工厂级回合事件
                // 订阅（构造器 addTurnSubscriber，见 dispatch）。此处不再注册任何
                // loop 级监听器。
                log.info("AgentLoop initialized successfully");
            }
        } catch (Exception e) {
            log.error("Failed to initialize AgentLoop", e);
        }
    }

    // ==== TurnSubscriber：回合事件流呈现（唯一显示通道） ====
    // 订阅挂工厂级表（构造器 AgentLoopFactory.addTurnSubscriber），模型切换换血 loop
    // 后仍存活。会话键过滤（非当前实例会话不派发）已由 AgentLoop.dispatchTurnEvent 完成。

    /**
     * 事件入口：通知线程不保证（ipc-worker / loop 线程 / EDT / 本地提交线程）。
     * 通知时快照会话代数（/new 翻转后到达的旧会话事件整段丢弃）；EDT 上零跳直派，
     * 否则 invokeLater。
     */
    @Override
    public void onTurnEvent(TurnEvent event) {
        final int generation = conversationGeneration;
        if (SwingUtilities.isEventDispatchThread()) {       // 当前已在EDT线程
            dispatch(event, generation);
        } else {
            SwingUtilities.invokeLater(() -> dispatch(event, generation));      // 投递到 EDT 队列排队
        }
    }

    /**
     * EDT 上的单入口分发：活回合集合（liveTurnIds）过滤全面接管——本地/IPC/孤儿
     * 回合同一渲染路径；INJECTED 无条件渲染。COMMAND_RESULT 仅
     * LOCAL_PANEL 源渲染（CLI/委派命令结果走其对端界面——HTTP 信封）。
     */
    private void dispatch(TurnEvent event, int generation) {
        if (generation != conversationGeneration) {
            return; // /new 后迟到：旧会话事件不得渲染进新聊天区
        }
        TurnHandle turn = event.turn();
        switch (event.kind()) {
            case TURN_STARTED -> {
                liveTurnIds.add(turn.id());
                // REPUBLISH 无 You 回显（原 INJECTED 事件已给过注入回显；echoText 为 null）
                if (turn.origin() != TurnOrigin.REPUBLISH) {
                    appendYouLine(turn.echoText());
                }
                armActiveTurn();
            }
            case PROGRESS -> {
                if (liveTurnIds.contains(turn.id())) {
                    handleProgressNow(event.progress(), turn.id());
                }
            }
            case TURN_COMPLETED -> {
                // 远程 /new 清屏（空闲路径）：不可见 IPC 命令回合无 STARTED（不在活回合
                // 集合），但其 cmdNew 已把会话数据清空——面板转录须随之清空翻代数，
                // 否则显示态与 session jsonl 永久分叉（「面板即将清理」的前提对
                // 远程重置同样成立）。本地 /new 不经此（handleNewCommand 先清屏再提交）。
                if (!turn.origin().isLocalPanel() && "/new".equals(turn.echoText())) {
                    clearTranscriptForRemoteReset();
                    return;
                }
                if (!liveTurnIds.remove(turn.id())) {
                    return; // 未领养的早到/迟到终态：无对应武装，不渲染不复位
                }
                // 回合终态收敛该回合全部流段（置 ended 使已排队合并 flush 失效 +
                // 收尾 spinner）——不依赖随后到达的 STREAM_ENDED（活回合过滤会丢弃）
                transcript.settleStreamTurn(turn.id());
                handleAgentResponse(event.response(), turn.id());
                recorder.onTurnTerminal();
            }
            case TURN_CANCELLED -> {
                if (!liveTurnIds.remove(turn.id())) {
                    return;
                }
                // 同上：被取消回合的流段即刻收敛——否则 Stop 后才 fire 的旧 flush
                // 会在 "Stopped." 行之下新建运行中的孤儿思考卡
                transcript.settleStreamTurn(turn.id());
                // 指示删除与按钮复位同判据（面板视角无活回合）：交叠活回合下被取消回合
                // 的终态不得清掉兄弟回合仍在用的 loading 指示。不再查
                // agentLoop.hasActiveRun——终态已派发而注入槽未摘的窗口内会误判
                // 「仍在跑」，且漏退役 loop 上的在跑回合
                if (liveTurnIds.isEmpty()) {
                    removeLoadingIndicator();
                    finishTurnAnimations();
                    setButtonToSendMode();
                }
                appendCancelLine(event.cause(), turn.origin());
                // 取消也是回合终态：延后的录制产物窗必须冲刷（对齐四终态全覆盖纪律）
                recorder.onTurnTerminal();
            }
            case INJECTED -> {
                // 本地注入回显统一走事件，不经面板自渲染/嗅探；
                // IPC 前缀（[from cli] 等）天然区分来源
                transcript.addSystemMessage("[Injected] You: " + event.message(),
                        org.gitee.jmeter.ai.gui.theme.ThemeColors.success());
            }
            case REJECTED_BUSY -> {
                transcript.addSystemMessage(
                        "Session busy: a turn is already running and rejected this message"
                                + " (queue full or delegation); retry later.",
                        org.gitee.jmeter.ai.gui.theme.ThemeColors.secondaryText());
            }
            case COMMAND_RESULT -> {
                if (!event.origin().isLocalPanel()) {
                    // 远程 /new 清屏（忙期路径）：Phase 2 同步命令在调用方线程执行
                    // cmdNew，会话数据已清空——面板转录须随之清空翻代数（同
                    // TURN_COMPLETED 分支的空闲路径口径）
                    if ("/new".equals(event.message())) {
                        clearTranscriptForRemoteReset();
                    }
                    return; // CLI/委派命令结果留在发起方对端界面（HTTP 信封）
                }
                appendYouLine(event.message());
                handleAgentResponse(event.response(), null);
            }
        }
    }

    /**
     * You 回显卡（TURN_STARTED 的 echoText / 本地命令的 raw）：用户气泡卡（头部
     * sender 标识承载 "You"，正文为消息原文）。
     */
    private void appendYouLine(String text) {
        transcript.addUserMessage(text);
    }

    // ==== goal 状态呈现（goal-status-ui）：GoalStateEvents 通道（独立于回合事件流） ====

    /**
     * goal 状态事件入口：回调线程不保证（工具池/loop 线程/EDT，可能在
     * resetFenceLock 内被同步调用）——恰一次 invokeLater，回调内不取任何锁
     * （契约见 GoalStateEvents.Listener）。快照 null 表示 goal 清除。
     */
    private void onGoalStateChanged(String sessionKey, GoalState.GoalSnapshot snapshot) {
        if (SwingUtilities.isEventDispatchThread()) {
            dispatchGoalSnapshot(sessionKey, snapshot);
        } else {
            SwingUtilities.invokeLater(() -> dispatchGoalSnapshot(sessionKey, snapshot));
        }
    }

    /** EDT 上的分发：会话外通知过滤（对齐 dispatchTurnEvent 口径）。 */
    private void dispatchGoalSnapshot(String sessionKey, GoalState.GoalSnapshot snapshot) {
        if (!sessionKey.equals(InstanceContext.currentSessionKey())) {
            return;
        }
        applyGoalSnapshot(snapshot);
    }

    /** 状态条 + 光晕的唯一驱动点（EDT；构造早期仅暂存，见 lastGoalSnapshot）。 */
    private void applyGoalSnapshot(GoalState.GoalSnapshot snapshot) {
        lastGoalSnapshot = snapshot;
        if (goalStrip == null || goalGlow == null) {
            return; // 构造早期窗口：由构造末尾的 flushGoalStrip 重放
        }
        goalStrip.applySnapshot(snapshot);
        if (snapshot == null) {
            goalGlow.off();
            return;
        }
        switch (snapshot.status()) {
            case ACTIVE -> {
                // 面板不可见时不点火（SHOWING_CHANGED 恢复可见时续跑）
                if (isShowing()) {
                    goalGlow.setGoalActive();
                }
            }
            case BLOCKED -> goalGlow.setGoalBlocked();
            default -> goalGlow.off(); // PAUSED（灰条本身即反馈）与终态展示链期间熄灭
        }
    }

    /** 构造末尾（EDT）冲刷暂存快照：hydrate/早期事件在 UI 字段就位后重放最新态。 */
    private void flushGoalStrip() {
        if (lastGoalSnapshot != null && goalStrip != null && goalGlow != null) {
            applyGoalSnapshot(lastGoalSnapshot);
        }
    }

    /**
     * 懒创建/重启后的 goal 状态恢复：进程内缓存优先，否则从 session 持久化读；
     * 初始呈现只认 ACTIVE/BLOCKED/PAUSED——终态历史不回放（recap 已在聊天流）。
     */
    private void hydrateGoalState() {
        SwingUtilities.invokeLater(() -> {
            String sessionKey = InstanceContext.currentSessionKey();
            GoalState.GoalSnapshot snapshot = GoalStateEvents.lastKnown(sessionKey);
            if (snapshot == null && agentLoop != null) {
                Session session = agentLoop.getSessionManager().get(sessionKey);
                GoalState goal = session == null ? null : GoalState.load(session);
                snapshot = goal == null ? null : goal.snapshot(sessionKey);
            }
            if (snapshot != null
                    && snapshot.status() != GoalState.Status.COMPLETED
                    && snapshot.status() != GoalState.Status.CANCELLED) {
                applyGoalSnapshot(snapshot);
            }
        });
    }

    /** ⏸：GUI 直写路线——引擎入口内部 hop 到 loop 执行器；忙期经 USER_STOP 取消链
     *  （终止行照常渲染、Stop 按钮经正常终态事件链归位）。 */
    private void requestGoalPause() {
        if (agentLoop != null) {
            agentLoop.pauseActiveGoal(InstanceContext.currentSessionKey());
        }
    }

    /** ▶：恢复 + 投放续跑片（REPUBLISH、不渲染 You 行、续跑预算续算）。 */
    private void requestGoalResume() {
        if (agentLoop != null) {
            agentLoop.resumePausedGoal(InstanceContext.currentSessionKey());
        }
    }

    /**
     * 回合开始前把界面置为「进行中」：按钮切到 Stop，聊天区末尾加一个加载提示。
     * 加载提示只需出现一次（loadingIndicatorArmed 拦截重复追加）。
     */
    private void armActiveTurn() {
        setButtonToStopMode();
        if (loadingIndicatorArmed) {
            return;
        }
        loadingIndicatorArmed = true;
        transcript.showThinking();
    }

    /**
     * 取消终止提示行（显示域对齐今日基线）：仅 IPC 源（CLI/委派，{@link
     * TurnOrigin#isIpcPeer()}）渲染结构化回执——本地回合的取消由 {@code stopActiveTask}
     * 的 "Stopped." 行交代，REPUBLISH 孤儿无对端调用方、回执文案无的放矢，同不渲染
     * （SILENT 亦然：其"抑制本地侧源"语义不因 cause 而放宽 IPC 判据）。RESET 一律
     * 不渲染（/new 清屏后回执属旧会话噪音）。
     */
    private void appendCancelLine(CancelCause cause, TurnOrigin origin) {
        if (cause == CancelCause.RESET || !origin.isIpcPeer()) {
            return;
        }
        String text;
        if (cause == CancelCause.TIMEOUT) {
            text = "Task cancelled: the caller's wait timed out and the turn was cancelled here.";
        } else {
            // USER_STOP 与 SILENT（对 IPC 源）共用人工终止回执文案
            text = "Task cancelled: stopped from this instance. "
                    + "Partial results (if any) have been returned to the caller.";
        }
        transcript.addSystemMessage(text,
                org.gitee.jmeter.ai.gui.theme.ThemeColors.secondaryText());
    }

    /**
     * 面板懒创建场景领养在跑的 IPC 回合（design.md「面板创建时机」边界）。
     *
     * <p>面板是懒构造的：委派/CLI 回合可能在面板存在之前就已开跑，其回合事件无人
     * 接收——本实例会话上仍有活跃回合时，构造完成即领养之：写入活回合集合（后续
     * PROGRESS/终态照常渲染）、追加提示行 + loading + 切 Stop 模式。已错过的中途
     * 进度不补放（Q12 决策：无事件缓冲）。仅构造路径调用；invokeLater 保证等 UI
     * 字段就绪后才执行。本地回合不领养（本地回合必经本面板提交，面板先于回合存在）。
     */
    private void adoptRunningIpcTurnIfNeeded() {
        SwingUtilities.invokeLater(() -> {
            AgentLoop loop = agentLoop;
            if (loop == null) {
                return;
            }
            loop.activeTurn(InstanceContext.currentSessionKey()).ifPresent(handle -> {
                if (handle.origin().isLocalPanel()) {
                    return; // 本地回合由本面板提交（面板先于回合存在），无需领养
                }
                if (!handle.visibleToPanel()) {
                    // 不可见 IPC 命令回合：发射端不发 STARTED/PROGRESS（无显示契约），
                    // 其命令回执属对端 HTTP 信封显示域——领养写入集合会让该终态经
                    // TURN_COMPLETED 渲染进本地面板（命令回执双渲染泄漏）
                    return;
                }
                if (handle.terminalEmitted()) {
                    // 「终态已发射、句柄未摘」的死回合（emitTerminal 与 whenComplete
                    // 摘柄之间的窗口）：终态已发给当时的订阅表（事件流无缓冲），此后
                    // 再无第二个终态（tryClaimTerminal 恰好一次）来解除武装——领养即
                    // 永久 loading+Stop，必须跳过
                    return;
                }
                liveTurnIds.add(handle.id());
                transcript.addSystemMessage(
                        "An IPC turn (delegation or CLI) is already running - it started "
                                + "before this panel was opened; live activity follows.",
                        org.gitee.jmeter.ai.gui.theme.ThemeColors.secondaryText());
                armActiveTurn();
            });
        });
    }

    /**
     * Get the appropriate AiService based on the current model selection.
     * NOTE: This method does NOT modify currentAiService to avoid side effects.
     * Uses AiServiceFactory to ensure LangSmith tracing is applied.
     */
    private AiService getAiServiceForCurrentModel() {
        String selectedModel = (String) modelSelector.getSelectedItem();
        if (selectedModel == null) {
            // For default case, use TracedAiService.wrap() for ClaudeService
            return TracedAiService.wrap(claudeService);
        }

        // 剥掉 UI 路由用的 "provider:" 前缀再进工厂：选择器条目是 provider+":"+model，
        // 连前缀进 createService 会命中另一条 cache key（spec+":"+前缀串），与构造期/
        // IpcServer 预热用裸 model 的同一逻辑服务分裂成两个实例 → switchAiService 里
        // newService != currentAiService → 重建 AgentLoop 单例、孤儿化 IPC 在跑回合。
        // 出向 API 请求不受影响：openai_compat 在 provider 内部、anthropic 在
        // createServiceForSpec 内部各自再剥一次前缀
        String modelId = selectedModel;
        int colon = selectedModel.indexOf(':');
        if (colon >= 0) {
            modelId = selectedModel.substring(colon + 1);
        }

        // Use AiServiceFactory to create the service
        // This will automatically wrap with LangSmith tracing if enabled
        AiService service = AiServiceFactory.createService(modelId);

        // Also update the raw service instance for model loading
        updateRawServiceForModel(selectedModel);

        return service;
    }

    /**
     * Update the raw service instance for model loading purposes.
     * This ensures the cached service instance (claudeService) has the correct
     * model set for model loading operations.
     */
    private void updateRawServiceForModel(String modelId) {
        if (modelId == null) return;

        if (modelId.contains(":")) {
            String[] parts = modelId.split(":", 2);
            String provider = parts[0];
            String modelName = parts[1];

            switch (provider) {
                // OpenAI 兼容前缀：路由经 AiServiceFactory 按调用解析模型，无需本地簿记。
                // case 标签须保留——落入 default 会把 openai 系模型名误簿记到 claudeService。
                case "openai", "deepseek", "zhipu", "moonshot", "minimax", "langcat", "ollama" -> {
                    log.info("Set {} provider model: {}", provider, modelName);
                }
                default -> {
                    claudeService.setModel(modelName);  // Anthropic API needs the bare model id (rejects a "provider:" prefix)
                    log.info("Set Anthropic provider model: {}", modelName);
                }
            }
        } else {
            // No provider prefix, assume Anthropic
            claudeService.setModel(modelId);
            log.info("Set Anthropic provider model: {}", modelId);
        }
    }

    /**
     * Switch the AI service based on the selected model.
     * This recreates the AgentLoop with the appropriate service.
     */
    private void switchAiService() {
        try {
            AiService newService = getAiServiceForCurrentModel();

            // Only recreate if service changed
            if (newService != currentAiService) {
                log.info("Switching AI service from {} to {}",
                        currentAiService.getName(), newService.getName());

                // Reset and recreate AgentLoop with new service
                AgentLoopFactory.reset();
                agentLoop = AgentLoopFactory.getAgentLoop(newService);

                if (agentLoop == null) {
                    log.warn("AgentLoop failed to initialize after service switch");
                } else {
                    // 回合事件订阅挂工厂级表（构造器 addTurnSubscriber），loop 重建后
                    // 由工厂自动重挂，此处无需再注册
                    log.info("AI service switched successfully to {}", newService.getName());
                    // Update currentAiService after successful switch
                    currentAiService = newService;
                }
            }
        } catch (Exception e) {
            log.error("Failed to switch AI service", e);
        }
    }

    /**
     * Displays a welcome message in the chat area.
     */
    private void displayWelcomeMessage() {
        log.info("Displaying welcome message");

        String welcomeMessage = "# Welcome to Gitee Ai - JMeter Agent\n\n" +
                "I'm here to help you with your JMeter test plan. You can ask me questions about JMeter, " +
                "request help with creating test elements, or get advice on optimizing your tests.\n\n" +
                "**Slash commands:**\n" +
                "- `/new` — Start a new conversation\n" +
                "- `/status` — Show agent status\n" +
                "- `/goal <objective>` — Start an autonomous goal: modify, verify, and fix the test plan until the hard standard passes\n" +
                "- `/help` — Show available commands\n\n" +
                "How can I assist you today?";

        // An inconsistent pair of plugin jar / dependency jar is reported here, where the user
        // looks first, in addition to jmeter.log (see PackagingCheck).
        String packagingProblem = org.gitee.jmeter.ai.utils.PackagingCheck.problem();
        final String rendered = packagingProblem == null ? welcomeMessage
                : "> **Installation problem**\n> " + packagingProblem + "\n\n" + welcomeMessage;

        // 构造线程不保证 EDT（面板懒创建路径）；TranscriptView 变更入口有 EDT 断言，
        // EDT 上保持同步渲染，非 EDT 自投 EDT
        Runnable append = () -> transcript.addAssistantMarkdown(rendered);
        if (EventQueue.isDispatchThread()) {
            append.run();
        } else {
            SwingUtilities.invokeLater(append);
        }
    }

    /**
     * 渲染代数 +1 并清空活回合集合：/new、"+"、关闭整合清空三处重置共用。旧会话的
     * 迟到渲染（代数快照不符）与旧回合的迟到终态（集合外）从此全部丢弃。只在 EDT 调用。
     */
    private void advanceRenderEpoch() {
        conversationGeneration++;
        liveTurnIds.clear();
        // 会话重置联动：指示器随转录清空一并归零（旧回合迟到的 USAGE 进度已在
        // dispatch 层被代数过滤，复位后无渗入）
        contextRing.reset();
        // 注意：GoalStrip 不随代数复位——goal 跨 /new 存活（Session.clear 保留
        // metadata，active 与 paused 均存活），这是行为锚，勿在此「顺手清掉」。
    }

    /**
     * Starts a new conversation by clearing the chat area and AgentLoop session.
     */
    private void startNewConversation() {
        log.info("Starting new conversation");

        advanceRenderEpoch();

        // 重置核心（与 cmdNew 共用）：中止在跑回合与子代理、代数 +1、归档/清空/落盘。
        // 走工厂跨实例路由（对齐 Stop 的 signalCancelAny 先例）：RESET 先触达当前+
        // 退役 loop 上该会话的在跑回合，重置核心在 self（面板持有的 loop，直构亦可）
        // 上执行
        if (agentLoop != null) {
            try {
                AgentLoopFactory.resetConversationAny(agentLoop, InstanceContext.currentSessionKey());
            } catch (RuntimeException e) {
                // getOrCreate 读失败（瞬时锁文件）会以 UncheckedIOException 响亮失败——
                // 这里在 EDT 上：吞掉并放弃本次重置（不清屏、不伪造新会话），绝不
                // 让未捕获异常砸 EDT
                log.error("New-conversation reset aborted (session file unreadable?)", e);
                return;
            }
        }

        // Clear the chat area
        transcript.clearTranscript();

        // Display welcome message
        displayWelcomeMessage();

        // 重置翻换代数后，垂死回合的取消终态渲染被代数过滤丢弃——无人回调复位 UI，
        // 须自行复位，否则 Stop 按钮常驻、Send 按钮停留在注入模式。
        removeLoadingIndicator();
        setButtonToSendMode();

        // A new chat is an explicit "back to the start" action: always re-pin to the bottom so
        // the welcome message is in view regardless of where the previous (now-cleared) log was
        // scrolled.
        scrollToBottom();
    }

    /**
     * Sends the message from the input field to the chat using AgentLoop.
     * 唯一入口（Enter 键 / Send 按钮 / Stop 模式下的注入 Send 都路由到此）：
     * 空串守卫 → /new 拦截 → {@link #submitToLoop}。busy 与否由 loop 的槽路由仲裁
     * （优先命令/忙期注入/开新回合三段路由），面板不再做 hasActiveRun 预路由。
     */
    private void sendMessage() {
        String message = messageField.getText().trim();
        if (message.isEmpty()) {
            return;
        }

        // /new starts a fresh conversation with a clean chat area — handle it
        // specially (covers Enter key and the default Send button).
        if ("/new".equals(message)) {
            handleNewCommand();
            return;
        }

        submitToLoop(message);
    }

    /**
     * Sole local submit point: hands the message to AgentLoop; all rendering
     * (You line, loading/Stop arming, progress, final state) is driven by the
     * turn event stream. The future is left to the original caller (CLI or
     * delegated turns); the panel does not hold it.
     */
    private void submitToLoop(String message) {
        log.info("Submitting user message: {}", message);

        messageField.setText("");

        // Ensure AgentLoop is initialized
        if (agentLoop == null) {
            log.warn("AgentLoop not initialized, attempting to reinitialize");
            initializeAgentLoop();
            if (agentLoop == null) {
                transcript.addSystemMessage("Agent Loop is not available. Please check your configuration.",
                        org.gitee.jmeter.ai.gui.theme.ThemeColors.error());
                setButtonToSendMode();
                return;
            }
        }

        // @-instance mentions ride along as structured references; empty keeps the legacy path.
        List<InstanceInfo> mentions = instanceMentionProvider.parseMentions(message);
        if (mentions.isEmpty()) {
            agentLoop.processMessage(message, InstanceContext.currentSessionKey());
        } else {
            agentLoop.processMessage(message, InstanceContext.currentSessionKey(), mentions);
        }
    }

    /**
     * Handle the {@code /new} command: flip the render generation, clear the chat,
     * then dispatch {@code /new} through the normal submit path. The "You: /new"
     * echo and the receipt are event-rendered: busy 期 cmdNew 同步执行（忙期注入路由 →
     * COMMAND_RESULT），空闲期经完整回合（TURN_STARTED 武装 + 终态自复位——刻意的
     * UX 差异③）。
     */
    private void handleNewCommand() {
        // /new 即重置：代数与活回合集合一并翻转（语义见 advanceRenderEpoch）。
        advanceRenderEpoch();

        // Clear the chat area for a fresh session.
        transcript.clearTranscript();

        submitToLoop("/new");
    }

    /**
     * 深度提炼记忆整合成功后,清空消息区并显示欢迎信息(视觉效果对齐「开启新会话」按钮)。
     * 由 {@link org.gitee.jmeter.ai.gui.CloseConsolidationDialog} 在提炼完成的 EDT 回调里调用;
     * 须在 EDT。面板未创建时 no-op。配套的数据层清空见
     * {@link org.gitee.jmeter.ai.agent.memory.CloseConsolidationCoordinator#clearCurrentSession()}。
     */
    public static void resetAfterConsolidation() {
        AiChatPanel panel = INSTANCE;
        if (panel == null) {
            return;
        }
        // 对齐 /new、"+"：代数与活回合集合一并翻转（语义见 advanceRenderEpoch）；
        // 取消路径无人回调复位，UI 须自行复位（退出取消后继续使用时不得留常驻 Stop 模式）
        panel.advanceRenderEpoch();
        panel.transcript.clearTranscript();
        panel.displayWelcomeMessage();
        panel.removeLoadingIndicator();
        panel.setButtonToSendMode();
    }

    /**
     * 远程 /new（CLI 直连/委派）的会话重置清屏：cmdNew 已在 loop 侧归档/清空/落盘，
     * 面板转录须随之清空并翻渲染代数（否则显示态与 session jsonl 永久分叉、旧会话
     * 迟到事件仍按旧代数放行渗入新会话）。触发点在 {@link #dispatch} 的
     * TURN_COMPLETED（空闲 Phase 3 命令回合终态）/ COMMAND_RESULT（忙期 Phase 2
     * 同步命令结果）两分支；本地 /new 不经此（handleNewCommand 先清屏再提交）。
     * 视觉口径对齐 {@link #resetAfterConsolidation}。只在 EDT（dispatch 内）调用。
     */
    private void clearTranscriptForRemoteReset() {
        advanceRenderEpoch();
        transcript.clearTranscript();
        displayWelcomeMessage();
        removeLoadingIndicator();
        setButtonToSendMode();
    }

    /**
     * Handle AgentLoop response callback（TURN_COMPLETED / 本地 COMMAND_RESULT 的
     * 共用收尾渲染）。只经 {@link #dispatch} 到达——入口处已做代数比对（EDT 上
     * 读写、同步路径无并发窗口），此处无需复查。
     *
     * @param turnId 回合 id（TURN_COMPLETED 路径）；COMMAND_RESULT 无句柄传 null——
     *               命令回合无 PROGRESS，永不命中渐进展示集合
     */
    private void handleAgentResponse(AgentResponse response, Long turnId) {
        // Remove the loading indicator——判据为面板视角无活回合（交叠活回合下兄弟
        // 终态不得清掉在跑回合仍在用的指示）；单指示不变式（armActiveTurn 幂等）
        // 保证 armed 位与转录指示一一对应。终态收尾动画态（活动卡/思考卡停止
        // spinner 并折叠，spec「终态折叠」——完成/取消/出错/空回复一致）同判据
        if (liveTurnIds.isEmpty()) {
            removeLoadingIndicator();
            finishTurnAnimations();
        }

        if (!response.isSuccess()) {
            transcript.addSystemMessage("Error: " + response.getErrorMessage(),
                    org.gitee.jmeter.ai.gui.theme.ThemeColors.error());
        } else {
            // Display tool call information only if not already shown progressively
            // （per-turn 判定：按本回合 id 查删渐进展示集合，兄弟回合的进度不得
            // 吞掉本回合的摘要、也不得使已渐进展示过的回合重复补显）
            if (turnId == null || !progressiveToolCallTurnIds.remove(turnId)) {
                boolean showToolCalls = org.gitee.jmeter.ai.utils.AiConfig.isChatShowToolCalls();

                if (showToolCalls && response.getToolEvents() != null && !response.getToolEvents().isEmpty()) {
                    displayToolCallInfo(turnId, response.getToolEvents());
                }
            }

            // streamedFinal：终答已流式呈现——按最终流段 id 原位重渲权威终答
            // （goal 后缀/标签剥离差异并入同卡），不新增重复卡。查无卡片（终答为
            // 空/纯思考流/面板晚领养）回退既有新增卡路径
            boolean renderedInPlace = response.isStreamedFinal()
                    && turnId != null
                    && response.getFinalStreamId() != null
                    && transcript.renderStreamedFinal(
                            turnId, response.getFinalStreamId(), response.getContent());
            if (!renderedInPlace) {
                processAiResponse(response.getContent());
            }
        }

        // Re-enable input
        messageField.setEnabled(true);
        // 仍有回合在跑（如紧随其后的 re-publish 孤儿回合、交叠的兄弟回合）时保持
        // Stop 模式，由最后一个终态复位。判据用面板视角的活回合集合：终态已到 EDT
        // 即视为本回合收尾——agentLoop.hasActiveRun 在「终态已派发、注入槽未摘」的
        // 收尾窗口内误判「仍在跑」，且漏退役 loop 上的在跑回合（换血后 Stop 仍须可见）
        if (liveTurnIds.isEmpty()) {
            setButtonToSendMode();
        }
        messageField.requestFocusInWindow();
    }

    /**
     * EDT 直渲染一条进度（无内层 invokeLater）：dispatch 已在 EDT 完成代数/活回合
     * 过滤，此处再跳一拍会让末条进度排到终态渲染之后（dispatch FIFO 先入队、内层
     * invokeLater 后入队）。事件流是唯一渲染权威（P2 4.1 已删旧 presenter 腿的
     * {@code handleProgress} 包装）。
     */
    /**
     * USAGE 载荷 → 环形指示器：分子 = 最近一次 LLM 调用输入 tokens（真实计费口径），
     * 分母 = 上下文窗口配置（governor 预算与 /status 同口径，实时读取）。只在 EDT
     * （{@code handleProgressNow} 由 dispatch 自投后调用）。
     */
    private void updateContextRing(Object payload) {
        if (payload instanceof Map<?, ?> usage) {
            Object prompt = usage.get("prompt_tokens");
            if (prompt instanceof Number n) {
                contextRing.update(n.longValue(), AiConfig.getContextWindowTokens());
            }
        }
    }

    private void handleProgressNow(ProgressUpdate update, long turnId) {
        // USAGE 载荷面向上下文用量指示器（非文本渲染域）：早退于 removeLoadingIndicator，
        // 不清 loading、不渲染聊天行（loading 武装只由回合生命周期规则管理）。
        if (update.getType() == ProgressUpdate.Type.USAGE) {
            updateContextRing(update.getPayload());
            return;
        }
        removeLoadingIndicator();

        switch (update.getType()) {
            case THINKING -> {
                // 渲染端去重（S9 口径）：adapter 照常向程序化回调发布 THINKING 全文；
                // 已流式呈现的回合在面板侧不重复渲染（已知边界：同回合中先流式、
                // 后非流式回退的调用其 THINKING 也会被按回合过滤——回退调用的正文
                // 经终答卡呈现，仅思考全文不重复显示）
                if (turnId == 0L || !transcript.hasStreamedEvents(turnId)) {
                    renderThinking(update.getMessage());
                }
            }
            case TOOL_STARTED -> {
                // 工具开始信号（载荷 = 本批 ToolCall 列表）：先于执行呈现运行态行
                // ——长工具（run_test/validate/web）执行期间不再空白；完成事件经
                // TOOL_CALL 原位替换为终态行
                if (update.getPayload() instanceof List<?> calls) {
                    for (Object call : calls) {
                        if (call instanceof org.gitee.jmeter.ai.agent.model.ToolCall tc) {
                            progressiveToolCallTurnIds.add(turnId);
                            transcript.addRunningToolActivity(turnId, tc.getName(),
                                    runningToolLine(tc));
                        }
                    }
                }
            }
            case TOOL_CALL -> {
                progressiveToolCallTurnIds.add(turnId);
                Object payload = update.getPayload();
                if (payload instanceof ToolEvent event) {
                    displaySingleToolEvent(turnId, event);
                } else {
                    renderToolHint(turnId, update.getMessage());
                }
            }
            case ERROR -> renderError(update.getMessage());
            case INTERMEDIATE_RESPONSE -> {
                // 渲染端去重（P0-1）：已流式呈现的回合不再把中间答案全文渲染为
                // 重复卡；发射端照常交付（IPC partialContent 累积口径不变）
                if (turnId == 0L || !transcript.hasStreamedEvents(turnId)) {
                    renderIntermediateResponse(update.getMessage());
                }
            }
            case STREAM_STARTED, CONTENT_DELTA, REASONING_DELTA, STREAM_ENDED -> {
                // 流段事件只认结构化载荷（message 恒空）；懒发射使首事件即首个
                // 可见增量——loading 在此移除正是「保留至首条可见增量」
                if (update.getPayload() instanceof org.gitee.jmeter.ai.agent.model.StreamDelta delta) {
                    transcript.streamDelta(turnId, delta);
                }
            }
            default -> renderProgress(update.getMessage());
        }
    }

    /**
     * 渲染 THINKING 进度：载荷可能是纯思考，也可能携带 {@code <think>…</think>} 包裹的
     * 思考 + 标签外的正文（结构化 reasoning_content 的展示形态，或模型内嵌标签）。
     * 按段拆分路由——思考段流入可折叠思考卡（ThinkingCard，运行中 spinner、答案到达
     * 自动折叠），标签外的正文按助手回复正文（markdown 卡）渲染，与思考内容区分。
     */
    private void renderThinking(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        for (TextUtils.ThinkSegment segment : TextUtils.splitThink(text)) {
            if (segment.thinking()) {
                transcript.appendReasoningToken(segment.text());
            } else {
                transcript.addAssistantMarkdown(segment.text());
            }
        }
    }

    private void renderToolHint(long turnId, String hint) {
        // 工具行携带回合身份路由（重叠活回合的活动组互不串组）
        transcript.addToolActivity(turnId, hint.stripTrailing());
    }

    private void renderProgress(String text) {
        transcript.addSystemMessage(text, org.gitee.jmeter.ai.gui.theme.ThemeColors.secondaryText());
    }

    private void renderError(String text) {
        transcript.addSystemMessage(text.stripTrailing(), org.gitee.jmeter.ai.gui.theme.ThemeColors.error());
    }

    private void renderIntermediateResponse(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        transcript.addAssistantMarkdown(text);
    }

    /**
     * Display tool call information in the chat area (fallback for non-progressive
     * mode): rendered into its own collapsed activity group so it reads as a
     * unit instead of interleaving with a sibling turn's running group.
     */
    private void displayToolCallInfo(Long turnId, List<ToolEvent> toolEvents) {
        transcript.finishActivityIfRunning();
        for (ToolEvent event : toolEvents) {
            displaySingleToolEvent(turnId != null ? turnId : 0L, event);
        }
        transcript.finishActivityIfRunning();
    }

    /**
     * Display a single tool event as an activity-group line: status glyph +
     * tool name + duration, with truncated args/result as indented follow-up
     * lines (the group body is monospaced plain text — no HTML surface).
     * 优先原位替换 TOOL_STARTED 预置的运行态占位行（同名并行按开始序配对）；
     * 无占位时按普通行追加。按回合身份路由（重叠回合互不串组）。
     */
    private void displaySingleToolEvent(long turnId, ToolEvent event) {
        int maxToolResultLength = org.gitee.jmeter.ai.utils.AiConfig.getChatToolResultMaxLength();

        String statusIcon;
        switch (event.getStatus()) {
            case OK -> statusIcon = "✓";
            case ERROR -> statusIcon = "✗";
            case TIMEOUT -> statusIcon = "⏱";
            case NOT_FOUND -> statusIcon = "?";
            default -> statusIcon = "-";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("🔧 ").append(statusIcon).append(' ').append(event.getToolName())
                .append(" [").append(event.getDurationMs()).append("ms]");

        sb.append(formatToolArgsBlock(event.getArguments(), maxToolResultLength));

        String detail = event.getDetail();
        if (detail != null && !detail.isEmpty()) {
            String displayDetail = detail.stripTrailing();
            if (detail.length() > maxToolResultLength) {
                displayDetail = detail.substring(0, maxToolResultLength)
                        + "...(truncated, total " + detail.length() + " chars)";
            }
            sb.append("\n  Result: ").append(displayDetail);
        }

        transcript.completeToolActivity(turnId, event.getToolName(), sb.toString());
    }

    /** 工具开始运行态行（终态经完成事件原位替换）：名称 + 参数预览。 */
    private static String runningToolLine(org.gitee.jmeter.ai.agent.model.ToolCall call) {
        StringBuilder sb = new StringBuilder();
        sb.append("🔧 ⋯ ").append(call.getName());
        sb.append(formatToolArgsBlock(call.getArguments(),
                org.gitee.jmeter.ai.utils.AiConfig.getChatToolResultMaxLength()));
        return sb.toString();
    }

    /** Args 块（超长截断）；无参数返回空串。 */
    private static String formatToolArgsBlock(
            java.util.Map<String, Object> arguments, int maxToolResultLength) {
        if (arguments == null || arguments.isEmpty()) {
            return "";
        }
        String argsStr = formatArguments(arguments);
        String displayArgs = argsStr.stripTrailing();
        if (argsStr.length() > maxToolResultLength) {
            displayArgs = argsStr.substring(0, maxToolResultLength)
                    + "...(truncated, total " + argsStr.length() + " chars)";
        }
        return "\n  Args: " + displayArgs;
    }

    /**
     * Format arguments map to a readable string.
     */
    private static String formatArguments(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "{}";
        }
        return arguments.toString();
    }

    /**
     * Stop the active AI task, triggered by the Stop button.
     *
     * <p>signalCancelAny（非阻塞：置 abort / interrupt / cancel future / 摘注入路由槽，
     * USER_STOP）保留在 EDT 同步执行——经工厂路由当前 + 退役 loop（模型切换换血后，
     * 在跑回合可能还挂在旧 loop 上，直发 agentLoop 会漏）。维持「UI 复位 ⇒ 路由槽
     * 必已摘除」不变式：STOP 后立即输入走正常发送，而非被注入垂死回合遭静默作废。
     * 垂死回合的收尾等待（≤5s）在后台线程。取消后的复位无条件执行（不依赖
     * TURN_CANCELLED 事件）：回合已终、终态事件仍在 EDT 队列未出队的毫秒窗口内点击
     * Stop 不死寂。
     */
    private void stopActiveTask() {
        if (agentLoop != null) {
            final String sessionKey = InstanceContext.currentSessionKey();
            AgentLoopFactory.signalCancelAny(sessionKey);
            CompletableFuture.runAsync(
                    () -> agentLoop.waitForCancellation(sessionKey, 5, TimeUnit.SECONDS));
        }
        removeLoadingIndicator();
        finishTurnAnimations();
        transcript.addSystemMessage("Stopped.",
                org.gitee.jmeter.ai.gui.theme.ThemeColors.secondaryText());
        setButtonToSendMode();
        messageField.requestFocusInWindow();
    }

    /**
     * 终态收尾动画态：活动卡与思考卡停止 spinner 并折叠（spec「终态折叠」——
     * 完成/取消/出错/空回复一致收尾，不得让 "Agent activity"/"Thinking" 卡在
     * 取消后无限旋转）。幂等，可安全多次调用。
     */
    private void finishTurnAnimations() {
        transcript.finishActivityIfRunning();
        transcript.finishReasoning();
    }

    private void setButtonToStopMode() {
        // Show the separate stop button
        stopButton.setVisible(true);

        // Send 按钮忙时改显 Insert——点击效果是把新消息插入当前运行回合；
        sendButton.setText("Insert");
        sendButton.setToolTipText("Insert the message into the running AI task");
    }

    private void setButtonToSendMode() {
        // Hide the stop button
        stopButton.setVisible(false);

        // Reset send button to normal behavior
        sendButton.setText("Send");
        sendButton.setToolTipText(null);
        sendButton.setEnabled(true);
        for (ActionListener al : sendButton.getActionListeners()) {
            sendButton.removeActionListener(al);
        }
        sendButton.addActionListener(e -> sendMessage());
    }

    /**
     * Removes the loading indicator (the thinking row component) from the
     * transcript. 武装位未置时 no-op——指示必不在转录里；置位时移除后清零。
     */
    private void removeLoadingIndicator() {
        if (!loadingIndicatorArmed) {
            return;
        }
        transcript.hideThinking();
        loadingIndicatorArmed = false;
    }

    /**
     * Scroll the chat viewport to the very bottom. Invoked on the EDT via {@code invokeLater} so
     * it runs after the layout pass has updated the scrollbar's maximum for the just
     * appended content. {@code setValue(max)} is clamped by the model to {@code max - extent}
     * (the true bottom) since the extent (viewport height) is stable.
     */
    private void scrollToBottom() {
        SwingUtilities.invokeLater(() -> {
            JScrollBar vertical = chatScrollPane.getVerticalScrollBar();
            vertical.setValue(vertical.getMaximum());
        });
    }

    /**
     * Processes an AI response and displays it in the chat area.
     * 
     * @param response The AI response to process
     */
    private void processAiResponse(String response) {
        if (response == null || response.isEmpty()) {
            transcript.addSystemMessage("No response from AI. Please try again.",
                    org.gitee.jmeter.ai.gui.theme.ThemeColors.error());
            log.warn("Empty AI response");
            return;
        }

        log.info("Processing AI response: {}", response.substring(0, Math.min(100, response.length())));

        // Add the AI response to the chat as an assistant markdown card
        // (smart auto-scroll is applied inside TranscriptView per insert).
        transcript.addAssistantMarkdown(response);
    }

    /**
     * Cleans up resources when the panel is no longer needed.
     */
    public void cleanup() {
        // Unregister property change listener
        UIManager.removePropertyChangeListener(this);

        // 摘工厂级回合事件订阅 + 单实例注册：面板销毁后不再接收回合事件，
        // 静态引用不再钉住本面板（防泄漏与幽灵渲染）。
        AgentLoopFactory.removeTurnSubscriber(this);
        // 摘 goal 状态订阅（按构造时登记的同一 listener 实例——方法引用每次生成
        // 新对象，必须持字段摘除）+ 停状态条/光晕动画（防 JMeter 会话后台空转）
        GoalStateEvents.removeListener(goalStateListener);
        if (goalStrip != null) {
            goalStrip.dispose();
        }
        if (goalGlow != null) {
            goalGlow.dispose();
        }
        // dispose 直接置 OFF 不经 setMode、无边沿回调——teardown 后自清一次残留
        // 光环像素（此时卡片矩形仍在，熄灭沿的清残影 repaint 在面板销毁前补上）
        repaintGlowBand();
        INSTANCE = null;

        // Detach from SelectionTracker (other consumers may still be subscribed,
        // so we don't call SelectionTracker.uninstall()).
        if (selectionTrackerListener != null) {
            SelectionTracker.removeListener(selectionTrackerListener);
            selectionTrackerListener = null;
        }
    }

    /**
     * Apply the current JMeter theme to the chat: a recursive re-theme of
     * every transcript card (each card reads ThemeColors at paint time, so
     * this refresh re-derives sender/body/tint colors and repaints them).
     * The scroll pane and its viewport stay non-opaque — the rounded display
     * shell paints the canvas behind them, and an opaque rectangular viewport
     * would box the shell's rounded corners in. Called once during
     * construction and again whenever the Look and Feel changes (see
     * {@link #propertyChange}).
     */
    private void refreshChatColors() {
        if (transcript == null || chatScrollPane == null) {
            return;
        }
        Runnable apply = () -> {
            chatScrollPane.setOpaque(false);
            chatScrollPane.getViewport().setOpaque(false);
            transcript.refreshTheme();
            applyControlBarTheme();
        };
        if (EventQueue.isDispatchThread()) {
            apply.run();
        } else {
            SwingUtilities.invokeLater(apply);
        }
    }

    /**
     * Re-styles the control rows around the input box (selection context bar,
     * ToAI toggle, model selector) with the chat design tokens.
     * Style only — no listener or layout change. Fonts are re-derived from the
     * LaF base on every call, so repeated invocations cannot compound.
     */
    private void applyControlBarTheme() {
        if (selectionContextBar != null) {
            selectionContextBar.applyTheme();
        }
        if (goalStrip != null) {
            goalStrip.applyTheme();
        }
        if (injectContextCheckBox != null) {
            injectContextCheckBox.setFont(UiTokens.caption(UIManager.getFont("Label.font")));
            injectContextCheckBox.setForeground(ThemeColors.secondaryText());
        }
        if (modelSelector != null) {
            // The slim combo UI re-pins itself inside updateUI (see the field's
            // construction); this path only keeps the caption font in step
            // with the active theme.
            modelSelector.setFont(UiTokens.caption(UIManager.getFont("ComboBox.font")));
        }
    }

    /**
     * Updates the font sizes of chat components based on JMeter's current scale
     * factor
     */
    private void updateFontSizes() {
        float scale = JMeterUIDefaults.INSTANCE.getScale();

        // Update chat area font (propagated to every message card)
        Font currentChatFont = UIManager.getFont("TextField.font");
        if (currentChatFont == null) {
            currentChatFont = transcript.getFont();
        }
        float newChatSize = baseChatFontSize * scale;
        Font newChatFont = currentChatFont.deriveFont(newChatSize);
        transcript.applyFont(newChatFont);

        // Update message field font
        Font currentMessageFont = messageField.getFont();
        float newMessageSize = baseMessageFontSize * scale;
        Font newMessageFont = currentMessageFont.deriveFont(newMessageSize);
        messageField.setFont(newMessageFont);
    }

    /**
     * Handles property change events, specifically for UI refresh events triggered
     * by zoom actions
     */
    @Override
    public void propertyChange(PropertyChangeEvent evt) {
        // Check if this is a UI refresh event
        if ("lookAndFeel".equals(evt.getPropertyName())) {
            // Update font sizes based on the current scale
            updateFontSizes();
            // Re-apply themed canvas + card colors so the chat follows the new Look and Feel
            refreshChatColors();
        }
    }

    /**
     * Gets a color from the current UIManager theme, falling back to a default if not available.
     *
     * @param key The UIManager color key
     * @param fallback The fallback color if the key is not found
     * @return The theme color or the fallback
     */
    private static Color getThemeColor(String key, Color fallback) {
        Color color = UIManager.getColor(key);
        return color != null ? color : fallback;
    }
}