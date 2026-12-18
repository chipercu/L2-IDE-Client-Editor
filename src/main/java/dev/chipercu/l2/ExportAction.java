package dev.chipercu.l2;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.ValidationInfo;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.EnumMap;
import java.util.EnumSet;

public final class ExportAction extends DumbAwareAction {
    private static final String TITLE = "Lineage II · Экспорт ассетов";

    @Override public void actionPerformed(@NotNull AnActionEvent event) {
        Project project = event.getProject();
        if (project == null) return;
        var prefs = PropertiesComponent.getInstance(project);
        var dialog = new Form(project, prefs);
        if (!dialog.showAndGet()) return;
        Path input = dialog.input(), output = dialog.output();
        var kinds = dialog.kinds();
        String filter = dialog.filter.getText().trim();
        prefs.setValue("l2.export.source", input.toString());
        prefs.setValue("l2.export.destination", output.toString());

        new Task.Backgroundable(project, TITLE, true) {
            private Exporter.Result result;
            private long lastUpdate;

            @Override public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                try {
                    result = Exporter.run(input, output, kinds, filter, text -> {
                        indicator.checkCanceled();
                        if (System.nanoTime() - lastUpdate > 80_000_000L) {
                            indicator.setText(text);
                            lastUpdate = System.nanoTime();
                        }
                    });
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }

            @Override public void onSuccess() {
                if (project.isDisposed()) return;
                String summary = "Экспортировано объектов — " + result.exported()
                        + "\nОшибок — " + result.errors()
                        + "\nПропущено повреждённых ключей — " + result.skippedKeys()
                        + "\nЗаменено некорректных UV-компонентов — " + result.invalidUv()
                        + "\n\n" + result.folder().resolve("manifest.json");
                if (result.errors() > 0 || result.skippedKeys() > 0 || result.invalidUv() > 0 || result.exported() == 0)
                    Messages.showWarningDialog(project, summary, TITLE);
                else Messages.showInfoMessage(project, summary, TITLE);
            }

            @Override public void onThrowable(@NotNull Throwable error) {
                if (!project.isDisposed()) Messages.showErrorDialog(project, error.toString(), TITLE);
            }
        }.queue();
    }

    private static final class Form extends DialogWrapper {
        final JTextField source = new JTextField(44), destination = new JTextField(44), filter = new JTextField();
        final EnumMap<Exporter.Kind,JCheckBox> options = new EnumMap<>(Exporter.Kind.class);

        Form(Project project, PropertiesComponent prefs) {
            super(project);
            setTitle(TITLE);
            setOKButtonText("Экспортировать");
            source.setText(prefs.getValue("l2.export.source", ""));
            String base = project.getBasePath();
            destination.setText(prefs.getValue("l2.export.destination",
                    base == null ? "" : Path.of(base, "assets", "l2").toString()));
            init();
        }

        Path input() { return Path.of(source.getText().trim()); }
        Path output() { return Path.of(destination.getText().trim()); }
        EnumSet<Exporter.Kind> kinds() {
            var selected = EnumSet.noneOf(Exporter.Kind.class);
            options.forEach((k, button) -> { if (button.isSelected()) selected.add(k); });
            return selected;
        }

        @Override protected JComponent createCenterPanel() {
            JPanel panel = new JPanel();
            panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
            panel.add(row("Пакет или папка клиента", source, true));
            panel.add(row("Каталог экспорта", destination, false));
            panel.add(row("Часть имени объекта (необязательно)", filter, false));
            JPanel types = new JPanel(new GridLayout(3, 2, 12, 4));
            types.setBorder(BorderFactory.createTitledBorder("Ресурсы"));
            for (var k : Exporter.Kind.values()) {
                String label = switch (k) {
                    case TEXTURE -> "Текстуры · PNG";
                    case STATIC -> "Статические меши · GLB";
                    case SKIN -> "Скелетные меши · GLB";
                    case ANIMATION -> "Анимации · GLB";
                    case MATERIAL -> "Материалы · JSON";
                    case EFFECT -> "Эмиттеры · JSONL";
                };
                var button = new JCheckBox(label, true);
                options.put(k, button);
                types.add(button);
            }
            panel.add(types);
            JPanel hint = new JPanel(new FlowLayout(FlowLayout.LEFT));
            hint.add(new JLabel("UTX, USX, UKX, U, UNR  ·  Каждый запуск создаёт новую папку."));
            panel.add(hint);
            return panel;
        }

        private JPanel row(String label, JTextField field, boolean files) {
            JPanel row = new JPanel(new BorderLayout(6, 4));
            row.setBorder(BorderFactory.createEmptyBorder(0, 4, 10, 4));
            row.add(new JLabel(label), BorderLayout.NORTH);
            row.add(field);
            if (field != filter) {
                JButton choose = new JButton("Обзор…");
                choose.addActionListener(e -> {
                    JFileChooser picker = new JFileChooser(field.getText());
                    picker.setFileSelectionMode(files ? JFileChooser.FILES_AND_DIRECTORIES : JFileChooser.DIRECTORIES_ONLY);
                    if (picker.showOpenDialog(row) == JFileChooser.APPROVE_OPTION)
                        field.setText(picker.getSelectedFile().getAbsolutePath());
                });
                row.add(choose, BorderLayout.EAST);
            }
            return row;
        }

        @Override protected ValidationInfo doValidate() {
            try {
                if (source.getText().isBlank() || !Files.isDirectory(input())
                        && !(Files.isRegularFile(input()) && Exporter.supported(input())))
                    return new ValidationInfo("Укажите пакет UE2 или каталог", source);
                if (!output().isAbsolute() || Files.exists(output()) && !Files.isDirectory(output()))
                    return new ValidationInfo("Укажите полный путь к каталогу", destination);
            } catch (InvalidPathException e) {
                return new ValidationInfo("Проверьте путь к файлам");
            }
            return kinds().isEmpty() ? new ValidationInfo("Выберите ресурсы для экспорта") : null;
        }
    }
}
