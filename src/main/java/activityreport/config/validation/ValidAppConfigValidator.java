package activityreport.config.validation;

import activityreport.config.AppConfig;
import activityreport.config.CliFlags;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Validator that checks if at least one provider is enabled in the application configuration.
 */
public class ValidAppConfigValidator implements ConstraintValidator<ValidAppConfig, AppConfig> {

    @Override
    public boolean isValid(AppConfig config, ConstraintValidatorContext context) {
        if (CliFlags.isHelpOrVersionRequested()) {
            return true;
        }

        if (config == null || config.providers() == null) {
            return true; // Let other validators handle null values
        }

        boolean hasEnabledProvider =
                config.providers().github().map(g -> g.enabled()).orElse(false) ||
                config.providers().jira().map(j -> j.enabled()).orElse(false) ||
                config.providers().zulip().map(z -> z.enabled()).orElse(false) ||
                config.providers().agent().map(a -> a.enabled()).orElse(false);

        if (!hasEnabledProvider) {
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate(
                    "At least one provider must be enabled (github, jira, zulip, or agent)")
                    .addConstraintViolation();
            return false;
        }

        return true;
    }
}
