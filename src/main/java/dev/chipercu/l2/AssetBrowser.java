package dev.chipercu.l2;

import dev.chipercu.l2.AssetCatalog.Item;
import dev.chipercu.l2.Exporter.Kind;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class AssetBrowser extends JPanel {
    private final ExecutorService loader = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "L2 asset reader");
        thread.setDaemon(true);
        return thread;
    });
    private final JLabel location = new JLabel("Пакеты UE2  /  экспорт L2-Bevy");
    private final JLabel status = new JLabel("Выберите источник");
    private final JLabel count = new JLabel(" ");
    private final JTextField query = new JTextField();
    private final JComboBox<String> types = new JComboBox<>(new String[]{
            "Все ресурсы", "Текстуры", "Статические меши", "Скелетные меши", "Анимации", "Эмиттеры", "Материалы"});
    private final JList<Item> list = new JList<>();
    private final PreviewCanvas canvas = new PreviewCanvas();
    private final JTextArea details = new JTextArea();
    private final JTabbedPane tabs = new JTabbedPane();
    private final JCheckBox wire = new JCheckBox("Каркас"), skeleton = new JCheckBox("Кости");
    private final JButton export = new JButton("Экспортировать выбранное…");
    private final JPanel animationBar = new JPanel(new BorderLayout(6,4));
    private final JPanel materialBar = new JPanel(new BorderLayout(6,4));
    private final JComboBox<AssetCatalog.Port> ports = new JComboBox<>();
    private final JComboBox<String> channels = new JComboBox<>(new String[]{"RGBA", "RGB", "Альфа"});
    private final JCheckBox sphere = new JCheckBox("На сфере", true);
    private final JComboBox<String> motions = new JComboBox<>(), clips = new JComboBox<>();
    private final JSlider scrub = new JSlider(0,1000);
    private final JToggleButton play = new JToggleButton("Пуск");
    private final JLabel clock = new JLabel();
    private final Timer timer = new Timer(33, e -> tick());
    private long lastTick;
    private boolean updating;
    private volatile int generation;
    private AssetCatalog catalog;
    private AssetCatalog.Preview scene;
    private PreviewGlb motion;
    private PreviewGlb.Clip clip;
    private float seconds;
    private List<Item> sequences = List.of();
    private final Consumer<Path> remember;
    private Path source;

    record Selection(Path input, Item item) {}

    AssetBrowser(Path previous, Path lastExport, Consumer<Path> remember, Consumer<Selection> onExport) {
        super(new BorderLayout(8, 8));
        this.remember = remember;
        setPreferredSize(new Dimension(1080, 670));
        JButton browse = new JButton("Открыть…"), recent = new JButton("Последний экспорт");
        recent.setEnabled(lastExport != null && Files.isDirectory(lastExport));
        browse.addActionListener(e -> {
            var chooser = new JFileChooser(source == null ? null : source.toFile());
            chooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) open(chooser.getSelectedFile().toPath());
        });
        recent.addActionListener(e -> open(lastExport));
        export.addActionListener(e -> onExport.accept(new Selection(source, list.getSelectedValue())));
        export.setEnabled(false);
        JPanel header = new JPanel(new BorderLayout(10,0));
        header.add(flow(browse, recent), BorderLayout.WEST);
        header.add(location);
        header.add(export, BorderLayout.EAST);
        add(header, BorderLayout.NORTH);

        list.setFixedCellHeight(26);
        list.setFixedCellWidth(295);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> owner, Object value,
                    int index, boolean selected, boolean focus) {
                super.getListCellRendererComponent(owner, value, index, selected, focus);
                if (value instanceof Item item) {
                    String prefix = item.type().substring(item.type().lastIndexOf('.')+1);
                    String shortName = item.name().substring(item.name().lastIndexOf('.')+1);
                    setText(shortName + "   ·   " + prefix);
                    setToolTipText(item.name());
                }
                return this;
            }
        });
        list.addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) selected(); });
        query.putClientProperty("JTextField.placeholderText", "Поиск по имени или классу");
        query.getDocument().addDocumentListener(new DocumentListener() {
            public void changedUpdate(DocumentEvent e) { filter(); }
            public void insertUpdate(DocumentEvent e) { filter(); }
            public void removeUpdate(DocumentEvent e) { filter(); }
        });
        types.addActionListener(e -> filter());
        JPanel filters = new JPanel(new GridLayout(2,1,0,5));
        filters.add(types);
        filters.add(query);
        JPanel left = new JPanel(new BorderLayout(0,6));
        left.add(filters, BorderLayout.NORTH);
        left.add(new JScrollPane(list));
        left.add(count, BorderLayout.SOUTH);
        left.setMinimumSize(new Dimension(185,150));

        JButton reset = new JButton("Сбросить вид");
        reset.addActionListener(e -> canvas.reset());
        wire.addActionListener(e -> canvas.options(wire.isSelected(), skeleton.isSelected()));
        skeleton.addActionListener(e -> canvas.options(wire.isSelected(), skeleton.isSelected()));
        JPanel right = new JPanel(new BorderLayout(0,5));
        right.add(flow(reset, wire, skeleton, new JLabel("Мышь · поворот     Колесо · масштаб     ПКМ · сдвиг")),
                BorderLayout.NORTH);
        right.add(canvas);
        JPanel selectors = new JPanel(new GridLayout(1,2,6,0));
        selectors.add(motions);
        selectors.add(clips);
        motions.setPrototypeDisplayValue("MFighter_anim");
        clips.setPrototypeDisplayValue("Animation clip");
        animationBar.add(selectors, BorderLayout.NORTH);
        animationBar.add(play, BorderLayout.WEST);
        animationBar.add(scrub);
        animationBar.add(clock, BorderLayout.EAST);
        animationBar.setVisible(false);
        materialBar.add(ports, BorderLayout.CENTER);
        materialBar.add(flow(channels, sphere), BorderLayout.EAST);
        materialBar.setVisible(false);
        ports.setPrototypeDisplayValue(new AssetCatalog.Port("Diffuse · package.group.texture", null));
        ports.addActionListener(e -> { if (!updating) material(); });
        channels.addActionListener(e -> { if (!updating) material(); });
        sphere.addActionListener(e -> material());
        var controls = new JPanel();
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));
        controls.add(animationBar);
        controls.add(materialBar);
        right.add(controls, BorderLayout.SOUTH);
        motions.addActionListener(e -> { if (!updating) loadMotion(); });
        clips.addActionListener(e -> { if (!updating) changeClip(); });
        play.addActionListener(e -> playback(play.isSelected()));
        scrub.addChangeListener(e -> {
            if (updating || clip == null) return;
            seconds = clip.duration()*scrub.getValue()/1000f;
            lastTick = System.nanoTime();
            showTime();
        });
        details.setEditable(false);
        details.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        tabs.addTab("Просмотр", right);
        tabs.addTab("Свойства и ссылки", new JScrollPane(details));
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, tabs);
        split.setDividerLocation(310);
        split.setResizeWeight(.25);
        add(split);
        add(status, BorderLayout.SOUTH);
        if (previous != null && Files.exists(previous)) open(previous);
    }

    private static JPanel flow(Component... components) {
        var panel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        for (Component c : components) panel.add(c);
        return panel;
    }

    private <T> void load(String title, Callable<T> work, Consumer<T> done) {
        int id = ++generation;
        status.setText(title);
        loader.execute(() -> {
            if (id != generation) return;
            try {
                T value = work.call();
                SwingUtilities.invokeLater(() -> {
                    if (id == generation) {
                        try { done.accept(value); } catch (RuntimeException ex) { fail(ex); }
                    }
                });
            } catch (Exception error) {
                SwingUtilities.invokeLater(() -> { if (id == generation) fail(error); });
            }
        });
    }

    private void fail(Exception error) {
        playback(false);
        status.setText(error.toString());
        details.setText(error.toString());
        canvas.clear("Не удалось открыть ресурс");
    }

    void open(Path path) {
        catalog = null;
        list.setListData(new Item[0]);
        clear();
        query.setText("");
        types.setSelectedIndex(0);
        source = path.toAbsolutePath();
        location.setText(source.getFileName() == null ? source.toString() : source.getFileName().toString());
        location.setToolTipText(source.toString());
        canvas.clear("Чтение списка объектов…");
        load("Чтение " + path, () -> AssetCatalog.open(path), loaded -> {
            catalog = loaded;
            remember.accept(source);
            sequences = loaded.items.stream().filter(i -> i.kind() == Kind.ANIMATION).toList();
            filter();
            if (!loaded.failures.isEmpty()) {
                details.setText(String.join("\n", loaded.failures));
                status.setText("Пропущено пакетов — " + loaded.failures.size() + " · " + loaded.failures.get(0));
            }
        });
    }

    private void filter() {
        if (catalog == null) return;
        int type = types.getSelectedIndex();
        String q = Materials.key(query.getText().trim());
        Item[] matches = catalog.items.stream().filter(i -> type == 0 || i.kind().ordinal()+1 == type)
                .filter(i -> q.isEmpty() || Materials.key(i.name()).contains(q) || Materials.key(i.type()).contains(q))
                .toArray(Item[]::new);
        list.setListData(matches);
        count.setText(matches.length + " из " + catalog.items.size());
        if (matches.length > 0) list.setSelectedIndex(0);
        else {
            clear();
            canvas.clear("Нет подходящих объектов");
            status.setText("Нет подходящих объектов");
        }
    }

    private void clear() {
        generation++;
        playback(false);
        clip = null;
        scene = null;
        motion = null;
        animationBar.setVisible(false);
        materialBar.setVisible(false);
        details.setText("");
        export.setEnabled(false);
        canvas.clear("Загрузка…");
    }

    private void selected() {
        clear();
        Item item = list.getSelectedValue();
        if (item == null || catalog == null) return;
        var current = catalog;
        export.setEnabled(item.original());
        if (item.kind() == Kind.MATERIAL || item.kind() == Kind.TEXTURE) {
            boolean shader = item.kind() == Kind.MATERIAL;
            load(item.name(), () -> shader ? current.ports(item) :
                    List.of(new AssetCatalog.Port(item.name(), item)), values -> {
                updating = true;
                sphere.setSelected(shader);
                channels.setSelectedIndex(shader ? 1 : 0);
                ports.setModel(new DefaultComboBoxModel<>(values.toArray(AssetCatalog.Port[]::new)));
                updating = false;
                materialBar.setVisible(true);
                material();
            });
            return;
        }
        load(item.name(), () -> current.load(item), preview -> {
            scene = preview;
            details.setText(scene.details());
            details.setCaretPosition(0);
            status.setText(item.name() + "    ·    " + scene.caption());
            tabs.setSelectedIndex(scene.mesh() == null && scene.image() == null ? 1 : 0);
            wire.setEnabled(scene.mesh() != null);
            skeleton.setEnabled(scene.mesh() != null && scene.mesh().parents.length > 0);
            canvas.show(scene, null);
            if (item.kind() == Kind.SKIN || item.kind() == Kind.ANIMATION) {
                updating = true;
                motions.removeAllItems();
                motions.addItem("Исходная поза");
                for (Item seq : sequences) motions.addItem(seq.name());
                motions.setSelectedIndex(item.kind() == Kind.ANIMATION ? sequences.indexOf(item)+1 : 0);
                motions.setEnabled(item.kind() == Kind.SKIN);
                updating = false;
                animationBar.setVisible(!sequences.isEmpty());
                if (item.kind() == Kind.ANIMATION) setMotion(scene.mesh());
                else {
                    setMotion(null);
                    var match = current.find(scene.mesh().animation);
                    if (match != null && sequences.contains(match)) motions.setSelectedIndex(sequences.indexOf(match)+1);
                }
            }
        });
    }

    private void material() {
        var port = (AssetCatalog.Port)ports.getSelectedItem();
        if (port == null || !materialBar.isVisible()) return;
        var current = catalog;
        boolean round = sphere.isSelected();
        int channel = channels.getSelectedIndex();
        boolean shader = list.getSelectedValue().kind() == Kind.MATERIAL;
        canvas.clear("Загрузка материала…");
        load(port.label(), () -> {
            var sample = current.load(port.target()).channel(channel);
            return round && sample.image() != null ? AssetCatalog.sphere(sample) : sample;
        }, preview -> {
            scene = preview;
            wire.setEnabled(preview.mesh() != null);
            skeleton.setEnabled(false);
            details.setText(preview.details());
            details.setCaretPosition(0);
            status.setText(port.target().name() + "    ·    " + preview.caption()
                    + (shader ? "    ·    Без шейдера UE2" : ""));
            tabs.setSelectedIndex(preview.mesh() == null && preview.image() == null ? 1 : 0);
            canvas.show(preview, null);
        });
    }

    private void loadMotion() {
        if (scene == null) return;
        generation++;
        setMotion(null);
        int i = motions.getSelectedIndex()-1;
        if (i < 0) return;
        var current = catalog;
        var item = sequences.get(i);
        load("Загрузка клипов · " + item.name(), () -> current.model(item), this::setMotion);
    }

    private void setMotion(PreviewGlb next) {
        motion = next;
        updating = true;
        clips.removeAllItems();
        if (motion != null) for (var a : motion.doc.animations()) clips.addItem(a.name());
        updating = false;
        changeClip();
    }

    private void changeClip() {
        playback(false);
        clip = null;
        if (scene == null) return;
        var item = list.getSelectedValue();
        status.setText(item.name() + "    ·    " + scene.caption());
        try {
            if (motion != null && clips.getSelectedIndex() >= 0)
                clip = motion.clip(clips.getSelectedIndex(), scene.mesh());
        } catch (RuntimeException e) { status.setText(e.getMessage()); }
        seconds = 0;
        canvas.setTime(0);
        canvas.show(scene, clip);
        play.setEnabled(clip != null);
        scrub.setEnabled(clip != null);
        clips.setEnabled(motion != null);
        clock.setText("");
        if (clip != null) { showTime(); playback(true); }
    }

    private void playback(boolean active) {
        active &= clip != null;
        play.setText(active ? "Пауза" : "Пуск");
        play.setSelected(active);
        lastTick = System.nanoTime();
        if (active) timer.start(); else timer.stop();
    }

    private void tick() {
        if (clip == null) return;
        long now = System.nanoTime();
        if (!scrub.getValueIsAdjusting() && canvas.isShowing()) {
            seconds = (seconds+(now-lastTick)/1e9f) % clip.duration();
            showTime();
        }
        lastTick = now;
    }

    private void showTime() {
        canvas.setTime(seconds);
        clock.setText(String.format(java.util.Locale.ROOT, "%.2f / %.2f с", seconds, clip.duration()));
        updating = true;
        scrub.setValue(Math.round(seconds/clip.duration()*1000));
        updating = false;
    }

    void stop() {
        generation++;
        timer.stop();
        loader.shutdownNow();
        canvas.stop();
    }
}
