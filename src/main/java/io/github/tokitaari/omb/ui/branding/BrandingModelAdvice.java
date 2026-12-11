package io.github.tokitaari.omb.ui.branding;

import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/** Makes the branding available to every page template as {@code branding}. */
@ControllerAdvice
public class BrandingModelAdvice {

    private final Branding branding;

    public BrandingModelAdvice(Branding branding) {
        this.branding = branding;
    }

    @ModelAttribute("branding")
    Branding branding() {
        return branding;
    }
}
