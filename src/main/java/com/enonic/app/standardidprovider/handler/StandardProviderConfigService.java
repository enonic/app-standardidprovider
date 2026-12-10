package com.enonic.app.standardidprovider.handler;

import java.util.List;

public interface StandardProviderConfigService
{
    boolean isDevMode();

    boolean isSuPasswordConfigured();

    boolean isAutologinJwtEnabled( String idProviderKey );

    boolean isAutologinBasicEnabled( String idProviderKey );

    long getAutologinJwtAcceptLeewaySeconds( String idProviderKey );

    long getAutologinJwtLifetimeSeconds( String idProviderKey );

    /**
     * The issuers other than XP whose tokens log in service accounts of the id provider.
     */
    List<FederatedIssuer> getAutologinJwtIssuers( String idProviderKey );
}
